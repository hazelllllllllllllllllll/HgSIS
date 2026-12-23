package org.hydrogen.documents;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

/**
 * PDF packet parity tests for the expanded {@link IepPlanDocument} and
 * {@link org.hydrogen.documents.template.IepPlanTemplate}.
 *
 * <p>Verifies that every section shown in the Split-Screen IEP / 504 Writing Studio's Live IEP
 * Document also renders cleanly into valid PDF bytes: human-readable disability and LRE labels,
 * IDEA Special Factors, State Assessment Pathway, Supplementary Aids, Short-Term Benchmarks nested
 * under Annual Goals, Secondary Transition Plan + Transfer of Rights, and Section 504 Major Life
 * Activities.
 */
class IepPlanTemplateParityTest {

    private final PdfDocumentRenderer renderer = new PdfDocumentRenderer();

    @Test
    void rendersFullExpandedIepDocumentWithAllStudioParitySections() throws IOException {
        DistrictHeader district = new DistrictHeader(
                "Huron Valley Schools", "63220", "Lakeland High School", "02145");
        StudentHeader student = new StudentHeader(
                "Maya", "Hernandez", LocalDate.of(2010, 4, 18),
                "HV-10421", "9876543210", "11", 2028, LocalDate.of(2024, 9, 3));

        IepPlanDocument.EligibilitySummary eligibility = new IepPlanDocument.EligibilitySummary(
                "SLD",
                List.of("SLI", "OHI"),
                "GEN_ED_80_PLUS",
                85,
                true,
                true,
                LocalDate.of(2026, 9, 10),
                LocalDate.of(2026, 10, 2),
                "SLD - Specific Learning Disability",
                List.of("SLI - Speech and Language Impairment", "OHI - Other Health Impairment"),
                "General Education 80% or More of the Day",
                "Documented regression in decoding fluency over summer breaks without structured literacy");

        List<IepPlanDocument.SpecialFactorItem> specialFactors = List.of(
                new IepPlanDocument.SpecialFactorItem(
                        "Behavior impedes learning",
                        true,
                        "Proactive check-in/check-out and FBA/BIP strategies reviewed by team."),
                new IepPlanDocument.SpecialFactorItem(
                        "Limited English Proficiency",
                        true,
                        "Bilingual Spanish/English scaffolds coordinated with Title III EL specialist."),
                new IepPlanDocument.SpecialFactorItem(
                        "Blind or Visual Impairment",
                        false,
                        ""),
                new IepPlanDocument.SpecialFactorItem(
                        "Communication Needs",
                        true,
                        "Expressive language graphic organizers in core academic classes."),
                new IepPlanDocument.SpecialFactorItem(
                        "Deaf or Hard of Hearing",
                        false,
                        ""),
                new IepPlanDocument.SpecialFactorItem(
                        "Assistive Technology",
                        true,
                        "Text-to-speech reader and speech-to-text drafting tool provided on Chromebook."));

        IepPlanDocument.AnnualGoal readingGoal = new IepPlanDocument.AnnualGoal(
                1,
                "Reading Comprehension",
                "Currently cites 1 piece of textual evidence with 65% accuracy on grade 11 passages.",
                "By October 2027, Maya will cite two pieces of explicit textual evidence to support inferences with 90% accuracy across 4 consecutive biweekly probes.",
                "90% accuracy across 4 consecutive biweekly probes",
                "Curriculum-based rubric and work samples",
                "Each grading period",
                "MI-ELA-RI.11-12.1",
                "Special Education Teacher",
                List.of(
                        new IepPlanDocument.GoalBenchmark(
                                1,
                                "Identify main claim and one supporting quote with 80% accuracy.",
                                "80% across 3 consecutive probes",
                                LocalDate.of(2027, 1, 22),
                                "In progress"),
                        new IepPlanDocument.GoalBenchmark(
                                2,
                                "Integrate two quotes with written inference explanation at 90% accuracy.",
                                "90% across 4 consecutive probes",
                                LocalDate.of(2027, 5, 28),
                                "Not started")));

        IepPlanDocument.TransitionSummary transition = new IepPlanDocument.TransitionSummary(
                "Enroll in a 2-year community college culinary and hospitality certificate program.",
                "Obtain part-time employment in a commercial kitchen after graduation.",
                "Manage personal monthly budget and independent public transit commute.",
                "Michigan Merit Curriculum with CTE Culinary Arts pathway and Career Readiness seminar.",
                List.of("Xello Career Matchmaker", "Casey Life Skills Assessment"),
                List.of("Michigan Rehabilitation Services (MRS)", "County Community Mental Health"),
                true,
                true,
                LocalDate.of(2026, 10, 15),
                LocalDate.of(2028, 4, 18),
                false);

        IepPlanDocument doc = new IepPlanDocument(
                district,
                student,
                IepPlanDocument.PlanKind.IEP,
                "Active",
                "Dana Director, M.Ed.",
                LocalDate.of(2026, 10, 15),
                LocalDate.of(2027, 10, 14),
                LocalDate.of(2029, 10, 14),
                eligibility,
                "Academic PLAAFP: Strong oral reasoning; decoding multisyllabic texts requires scaffolds.\n"
                        + "Functional PLAAFP: Advocates appropriately for testing breaks.",
                List.of(readingGoal),
                List.of(new IepPlanDocument.AccommodationItem(
                        "Testing",
                        "Extended time (1.5x) on quizzes, tests, and state assessments",
                        "All settings (Host schools included)")),
                List.of(new IepPlanDocument.RelatedService(
                        "Speech-Language Therapy",
                        "Related Service",
                        45,
                        "per week",
                        LocalDate.of(2026, 10, 16),
                        LocalDate.of(2027, 10, 14),
                        "Resource Room",
                        "SLP")),
                List.of(
                        new IepPlanDocument.TeamSignature("Dana Director, M.Ed.", "Case Manager", LocalDate.of(2026, 10, 15), true),
                        new IepPlanDocument.TeamSignature("Elena Hernandez", "Parent / Legal Guardian", LocalDate.of(2026, 10, 15), true)),
                specialFactors,
                "Standard with accommodations",
                List.of("Audio textbook library", "Preferential seating near point of instruction"),
                transition,
                List.of());

        String xhtml = renderer.renderXhtml(doc);
        assertThat(xhtml)
                .contains("SLD - Specific Learning Disability")
                .contains("General Education 80% or More of the Day")
                .contains("Special Factors, State Assessment, and Supplementary Aids")
                .contains("Short-Term Benchmarks / Objectives:")
                .contains("Secondary Transition Plan and Transfer of Rights");

        byte[] pdfBytes = renderer.renderPdf(doc);
        assertValidPdfHeader(pdfBytes);

        String pdfText = extractText(pdfBytes);
        assertThat(pdfText)
                .contains("Individualized Education Program (IEP)")
                .contains("Huron Valley Schools")
                .contains("Maya Hernandez")
                // Human-readable disability & LRE labels + ESY rationale
                .contains("SLD - Specific Learning Disability")
                .contains("SLI - Speech and Language Impairment")
                .contains("OHI - Other Health Impairment")
                .contains("General Education 80% or More of the Day")
                .contains("85%")
                .contains("Documented regression in decoding fluency over summer breaks")
                // Special Factors, State Assessment Pathway, Supplementary Aids
                .contains("Behavior impedes learning")
                .contains("Proactive check-in/check-out and FBA/BIP strategies reviewed by team.")
                .contains("Limited English Proficiency")
                .contains("Assistive Technology")
                .contains("Standard with accommodations")
                .contains("Audio textbook library")
                .contains("Preferential seating near point of instruction")
                // Annual Goal + nested Short-Term Benchmarks
                .contains("Reading Comprehension")
                .contains("Short-Term Benchmarks / Objectives:")
                .contains("Identify main claim and one supporting quote with 80% accuracy.")
                .contains("80% across 3 consecutive probes")
                .contains("2027-01-22")
                .contains("Integrate two quotes with written inference explanation at 90% accuracy.")
                .contains("2027-05-28")
                // Secondary Transition Plan + Transfer of Rights
                .containsIgnoringCase("Secondary Transition Plan and Transfer of Rights")
                .contains("2-year community college culinary and hospitality certificate program")
                .contains("commercial kitchen after graduation")
                .contains("personal monthly budget and independent public transit commute")
                .contains("Michigan Merit Curriculum with CTE Culinary Arts pathway")
                .contains("Xello Career Matchmaker")
                .contains("Michigan Rehabilitation Services (MRS)")
                .contains("Obtained")
                .contains("Notified on 2026-10-15")
                .contains("2028-04-18")
                // Accommodations, Services, Signatures
                .contains("Extended time (1.5x)")
                .contains("Speech-Language Therapy")
                .contains("Elena Hernandez")
                .doesNotContain("Section 504 Substantially Limited Major Life Activities");
    }

    @Test
    void rendersSection504PlanWithMajorLifeActivitiesAndXmlEscaping() throws IOException {
        DistrictHeader district = new DistrictHeader(
                "Huron Valley Schools", "63220", "Lakeland High School", "02145");
        StudentHeader student = new StudentHeader(
                "Devon", "O'Brien", LocalDate.of(2011, 7, 9),
                "HV-20504", "1122334455", "10", 2029, LocalDate.of(2025, 9, 2));

        IepPlanDocument plan504 = new IepPlanDocument(
                district,
                student,
                IepPlanDocument.PlanKind.SECTION_504,
                "Active",
                "Casey Counselor",
                LocalDate.of(2026, 11, 3),
                LocalDate.of(2027, 11, 2),
                LocalDate.of(2029, 11, 2),
                null,
                "Student manages ADHD & anxiety <documented 504 impact> requiring quiet testing.",
                List.of(),
                List.of(new IepPlanDocument.AccommodationItem(
                        "Testing",
                        "Small-group distraction-reduced testing environment",
                        "All classroom & state tests")),
                List.of(),
                List.of(new IepPlanDocument.TeamSignature("Casey Counselor", "504 Coordinator", LocalDate.of(2026, 11, 3), true)),
                List.of(),
                "",
                List.of(),
                null,
                List.of("Reading", "Concentrating", "Executive functioning"));

        String xhtml = renderer.renderXhtml(plan504);
        assertThat(xhtml)
                .contains("Section 504 Substantially Limited Major Life Activities")
                .contains("Reading; Concentrating; Executive functioning")
                .contains("&lt;documented 504 impact&gt;")
                .doesNotContain("<documented 504 impact>");

        byte[] pdfBytes = renderer.renderPdf(plan504);
        assertValidPdfHeader(pdfBytes);

        String pdfText = extractText(pdfBytes);
        assertThat(pdfText)
                .contains("Section 504 Accommodation Plan")
                .contains("Devon O'Brien")
                .containsIgnoringCase("Section 504 Substantially Limited Major Life Activities")
                .contains("Reading; Concentrating; Executive functioning")
                .contains("Small-group distraction-reduced testing environment")
                .doesNotContainIgnoringCase("Secondary Transition Plan and Transfer of Rights")
                .doesNotContainIgnoringCase("Special Factors, State Assessment, and Supplementary Aids");
    }

    @Test
    void backwardsCompatibleConstructorsStillRenderCleanValidPdf() throws IOException {
        DistrictHeader district = new DistrictHeader("Plainwell Schools", "03010", "Plainwell High", "01100");
        StudentHeader student = new StudentHeader(
                "Alex", "Kim", LocalDate.of(2012, 1, 10),
                "PW-101", "2233445566", "09", 2030, LocalDate.of(2026, 9, 1));

        IepPlanDocument legacyIep = new IepPlanDocument(
                district,
                student,
                IepPlanDocument.PlanKind.IEP,
                "Draft",
                "Morgan CaseMgr",
                LocalDate.of(2026, 10, 1),
                LocalDate.of(2027, 10, 1),
                LocalDate.of(2029, 10, 1),
                new IepPlanDocument.EligibilitySummary(
                        "Specific Learning Disability",
                        List.of(),
                        "Resource Support",
                        80,
                        false,
                        false,
                        null,
                        null),
                "Baseline reading performance summary.",
                List.of(new IepPlanDocument.AnnualGoal(
                        1, "Writing", "55% rubric", "85% rubric across 3 essays",
                        "85% rubric", "Writing samples", "Quarterly", "MI-ELA-W.9", "Special Ed Teacher")),
                List.of(),
                List.of(),
                List.of());

        byte[] pdfBytes = renderer.renderPdf(legacyIep);
        assertValidPdfHeader(pdfBytes);
        String text = extractText(pdfBytes);
        assertThat(text)
                .contains("Alex Kim")
                .contains("Specific Learning Disability")
                .contains("Resource Support")
                .contains("85% rubric across 3 essays")
                .doesNotContain("Short-Term Benchmarks / Objectives:")
                .doesNotContain("Secondary Transition Plan and Transfer of Rights");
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
