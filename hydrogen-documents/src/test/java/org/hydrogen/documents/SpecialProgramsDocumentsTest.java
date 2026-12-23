package org.hydrogen.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM verification suite for Special Programs zero-egress PDF documents
 * ({@link PwnDocument}, {@link GoalProgressDocument}) rendered via {@link PdfDocumentRenderer}.
 */
class SpecialProgramsDocumentsTest {

    private static final String HONEYPOT_SECRET = "SPED_HONEYPOT_NETWORK_SECRET_44109";

    private final PdfDocumentRenderer renderer = new PdfDocumentRenderer();

    @Test
    void rendersEnglishPwnWithAllSevenIdeaElementsMetadataAndDigest() throws IOException {
        PwnDocument pwn = sampleEnglishPwn();

        String xhtml = renderer.renderXhtml(pwn);
        assertThat(xhtml)
                .contains("lang=\"en\"")
                .contains("hydrogen://pack/active.css")
                .doesNotContain("https://")
                .doesNotContain("file://");
        assertThat(xhtml.replace("xmlns=\"http://www.w3.org/1999/xhtml\"", ""))
                .doesNotContain("http://");

        byte[] pdfBytes = renderer.renderPwn(pwn);
        assertValidPdfHeader(pdfBytes);

        try (PDDocument pdf = Loader.loadPDF(pdfBytes)) {
            String text = extractNormalizedText(pdf);
            assertThat(text)
                    .contains("Ann Arbor Public Schools")
                    .contains("Pioneer High School")
                    .contains("Liam Chen")
                    .contains("AA-8832")
                    .contains("5566778899")
                    .contains("PWN-2026-0142")
                    .contains("10/14/2026")
                    .contains("2026-10-14 14:30 UTC")
                    .contains("Sarah Jenkins, M.Ed.")
                    .contains("a1b2c3d4e5f60718293a4b5c6d7e8f90123456789abcdef0123456789abcdef0")
                    .containsIgnoringCase("1. Action Proposed or Refused by the District")
                    .contains("Initiate Specialized Reading Instruction and Speech-Language Consultation")
                    .containsIgnoringCase("2. Explanation of Why the District Proposes or Refuses the Action")
                    .contains("Multidisciplinary Evaluation Team findings confirmed Specific Learning Disability")
                    .containsIgnoringCase("3. Evaluation Procedures, Assessments, Records, or Reports Used as a Basis")
                    .contains("October 2026 MET academic achievement battery and classroom curriculum probes")
                    .containsIgnoringCase("4. Other Options Considered and Reasons Those Options Were Rejected")
                    .contains("Continued general education Tier-2 reading intervention alone was rejected")
                    .containsIgnoringCase("5. Other Factors Relevant to the District's Proposal or Refusal")
                    .contains("Parent requested afternoon scheduling to preserve core laboratory science block")
                    .containsIgnoringCase("6. Procedural Safeguards Statement")
                    .contains("Parents of a child with a disability have protection under IDEA procedural safeguards")
                    .containsIgnoringCase("7. Sources for Parents to Contact for Assistance")
                    .contains("Michigan Alliance for Families (800-552-4821) and District Special Education Desk")
                    .contains("Confidential education record");

            PDDocumentInformation info = pdf.getDocumentInformation();
            assertThat(info).isNotNull();
            assertThat(info.getTitle()).isEqualTo("Prior Written Notice");
            assertThat(info.getCreator()).isEqualTo("Hydrogen SIS");
            assertThat(info.getProducer()).isEqualTo("Hydrogen SIS");
            assertThat(info.getAuthor()).isNullOrEmpty();
        }
    }

    @Test
    void rendersSpanishPwnPreservingLatinAccentsWithoutGlyphSubstitution() throws IOException {
        PwnDocument pwnEs = new PwnDocument(
                new DistrictHeader("Escuelas Públicas de Grand Rapids", "41010", "Escuela Secundaria Central", "00412"),
                new StudentHeader("Sofía", "Hernández-Muñoz", LocalDate.of(2012, 6, 8), "GR-5510", "7711223344", "08", 2030, LocalDate.of(2024, 9, 3)),
                "PWN-2026-ES-009",
                "es",
                LocalDate.of(2026, 10, 20),
                Instant.parse("2026-10-20T16:00:00Z"),
                "9f8e7d6c5b4a3928172635445362718090a1b2c3d4e5f60718293a4b5c6d7e8f",
                "Lic. María Gómez, Coordinadora de Educación Especial",
                "Proponer la evaluación inicial multidisciplinaria bajo IDEA Parte B.",
                "El equipo revisó los resultados de lectura y matemática del período de otoño.",
                "Informe de intervención MTSS, evaluación diagnóstica y observación en el aula.",
                "Continuar únicamente con apoyos generales fue rechazado por progreso insuficiente.",
                "Se coordinará intérprete de español para todas las reuniones del equipo IEP.",
                "Los padres tienen protección legal bajo las Garantías Procesales de IDEA.",
                "Comuníquese con Michigan Alliance for Families o la Mesa de Educación Especial del Distrito."
        );

        byte[] pdfBytes = renderer.renderPwn(pwnEs);
        assertValidPdfHeader(pdfBytes);

        String text = extractText(pdfBytes);
        assertThat(text)
                .contains("Notificación Previa por Escrito (IDEA 34 CFR 300.503)")
                .contains("Sofía Hernández-Muñoz")
                .contains("Escuelas Públicas de Grand Rapids")
                .containsIgnoringCase("1. Acción Propuesta o Rechazada por el Distrito")
                .contains("evaluación inicial multidisciplinaria")
                .contains("intérprete de español")
                .contains("Garantías Procesales de IDEA")
                .doesNotContain("#");
    }

    @Test
    void rendersGoalProgressReportInEnglishSpanishMultiPageAndEmptyStates() throws IOException {
        GoalProgressDocument reportEn = sampleEnglishGoalProgress();

        byte[] pdfBytes = renderer.renderGoalProgress(reportEn);
        assertValidPdfHeader(pdfBytes);

        try (PDDocument pdf = Loader.loadPDF(pdfBytes)) {
            String text = extractNormalizedText(pdf);
            assertThat(text)
                    .contains("Kalamazoo Public Schools")
                    .contains("Loy Norrix High School")
                    .contains("Maya Patel")
                    .contains("IEP Goal Progress Report")
                    .contains("Marking Period 1 (Fall 2026)")
                    .contains("11/06/2026")
                    .contains("Jordan Alvarez, M.Ed.")
                    .contains("Goal 1 - Reading Comprehension")
                    .contains("SP - Sufficient Progress")
                    .contains("cite two pieces of textual evidence")
                    .contains("90% accuracy across 4 consecutive biweekly probes")
                    .contains("82% mean across 4 probes (up from 68% baseline)")
                    .contains("2 of 3 benchmarks met")
                    .contains("Student independently annotates informational passages")
                    .contains("Goal 2 - Expressive Language")
                    .contains("MP - Mastery Achieved")
                    .contains("3 of 3 benchmarks met")
                    .contains("Confidential education record");

            PDDocumentInformation info = pdf.getDocumentInformation();
            assertThat(info.getCreator()).isEqualTo("Hydrogen SIS");
            assertThat(info.getProducer()).isEqualTo("Hydrogen SIS");
        }

        // Spanish Goal Progress Report
        GoalProgressDocument reportEs = new GoalProgressDocument(
                reportEn.district(),
                new StudentHeader("Mateo", "Álvarez", LocalDate.of(2013, 4, 15), "KPS-2104", "6677889900", "07", 2031, LocalDate.of(2025, 8, 25)),
                "IEP",
                "Trimestre 1 (Otoño 2026)",
                LocalDate.of(2026, 11, 6),
                "Elena Morales",
                "es-MX",
                List.of(new GoalProgressDocument.GoalProgressLine(
                        1,
                        "Comprensión Lectora",
                        "Identificará la idea principal en textos informativos con 85% de precisión.",
                        "85% en 3 evaluaciones consecutivas",
                        "PS",
                        "Progreso Suficiente",
                        "Promedio de 80% en 4 pruebas semanales",
                        "Muestra avance constante en vocabulario académico.",
                        "2 de 3 objetivos intermedios cumplidos"
                ))
        );

        String spanishText = extractText(renderer.renderGoalProgress(reportEs));
        assertThat(spanishText)
                .contains("Informe de Progreso de Metas (IEP)")
                .contains("Mateo Álvarez")
                .contains("Trimestre 1 (Otoño 2026)")
                .contains("Meta 1 - Comprensión Lectora")
                .contains("PS - Progreso Suficiente")
                .contains("2 de 3 objetivos intermedios cumplidos");

        // Multi-page pagination check (16 goals)
        List<GoalProgressDocument.GoalProgressLine> manyGoals = new ArrayList<>();
        for (int i = 1; i <= 16; i++) {
            manyGoals.add(new GoalProgressDocument.GoalProgressLine(
                    i,
                    "Academic Domain " + i,
                    "By June 2027, student will demonstrate measurable skill mastery on benchmark series " + i + " with 85% accuracy.",
                    "85% accuracy across 4 consecutive trials",
                    "SP",
                    "Sufficient Progress",
                    "Recent probe average: " + (70 + (i % 15)) + "% across 4 assessments",
                    "Consistent weekly growth observed during structured small-group instruction.",
                    "2 of 4 benchmarks met"
            ));
        }
        GoalProgressDocument multiPage = new GoalProgressDocument(
                reportEn.district(),
                reportEn.student(),
                "IEP",
                "Semester 1",
                LocalDate.of(2027, 1, 22),
                "Jordan Alvarez, M.Ed.",
                "en",
                manyGoals
        );
        byte[] multiPagePdf = renderer.renderGoalProgress(multiPage);
        try (PDDocument pdf = Loader.loadPDF(multiPagePdf)) {
            assertThat(pdf.getNumberOfPages()).isGreaterThan(1);
            String fullText = extractNormalizedText(pdf);
            assertThat(fullText)
                    .contains("Page 1 of " + pdf.getNumberOfPages())
                    .contains("Page " + pdf.getNumberOfPages() + " of " + pdf.getNumberOfPages())
                    .contains("Goal 16 - Academic Domain 16");
        }

        // Empty goal list state
        GoalProgressDocument emptyGoals = new GoalProgressDocument(
                reportEn.district(),
                reportEn.student(),
                "Section 504",
                "Quarter 2",
                LocalDate.of(2027, 1, 22),
                "Jordan Alvarez, M.Ed.",
                "en",
                List.of()
        );
        String emptyText = extractText(renderer.renderGoalProgress(emptyGoals));
        assertThat(emptyText)
                .contains("Section 504 Goal Progress Report")
                .contains("No goal progress entries recorded for this grading period.");
    }

    @Test
    void rejectsUnsupportedLocalesAndPointsCallersToUtf8PrintView() {
        for (String unsupportedLocale : List.of("zh", "ja", "ko", "hi")) {
            PwnDocument unsupportedPwn = pwnWithLocale(unsupportedLocale);
            GoalProgressDocument unsupportedProgress = goalProgressWithLocale(unsupportedLocale);

            assertThatThrownBy(() -> renderer.renderPwn(unsupportedPwn))
                    .as("renderPwn must reject locale %s", unsupportedLocale)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("UTF-8 print view")
                    .hasMessageContaining("'en', 'es', 'ar', 'bn'");

            assertThatThrownBy(() -> renderer.renderGoalProgress(unsupportedProgress))
                    .as("renderGoalProgress must reject locale %s", unsupportedLocale)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("UTF-8 print view")
                    .hasMessageContaining("'en', 'es', 'ar', 'bn'");
        }
    }

    @Test
    void adversarialPayloadsAndUrlsInSpecialProgramsDocumentsMakeZeroExternalNetworkCalls() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        HttpServer honeypot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        honeypot.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] body = HONEYPOT_SECRET.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        honeypot.start();
        try {
            String localUrl = "http://127.0.0.1:" + honeypot.getAddress().getPort() + "/ssrf-probe";
            String payload = "Review <img src=\"" + localUrl + "\"/> & <link href=\"http://169.254.169.254/latest/meta-data/\"/> file:///etc/passwd \u0000\u0007\u000B\u001F";

            PwnDocument adversarialPwn = new PwnDocument(
                    new DistrictHeader("District <North> & South", "81010", "School 'A'", "01001"),
                    new StudentHeader("Alex\u0000", "O'Connor <script>alert(1)</script>", LocalDate.of(2011, 3, 12), "S-1", "1112223334", "09", 2029, LocalDate.of(2025, 9, 1)),
                    "PWN-SEC-1",
                    "en",
                    LocalDate.of(2026, 10, 14),
                    Instant.parse("2026-10-14T12:00:00Z"),
                    "0123456789abcdef",
                    "Case Manager",
                    payload,
                    payload,
                    payload,
                    payload,
                    payload,
                    payload,
                    payload
            );

            String pwnXhtml = renderer.renderXhtml(adversarialPwn);
            assertThat(pwnXhtml)
                    .doesNotContain("\u0000")
                    .doesNotContain("\u0007")
                    .doesNotContain("\u000B")
                    .doesNotContain("\u001F")
                    .doesNotContain("<img src=")
                    .doesNotContain("<script>")
                    .contains("&lt;img src=&quot;");

            byte[] pwnPdf = renderer.renderPwn(adversarialPwn);
            assertValidPdfHeader(pwnPdf);

            GoalProgressDocument adversarialProgress = new GoalProgressDocument(
                    adversarialPwn.district(),
                    adversarialPwn.student(),
                    "IEP",
                    "Marking Period 1",
                    LocalDate.of(2026, 11, 1),
                    "Case Manager",
                    "en",
                    List.of(new GoalProgressDocument.GoalProgressLine(
                            1,
                            "Reading",
                            payload,
                            payload,
                            "SP",
                            "Sufficient Progress",
                            payload,
                            payload,
                            payload
                    ))
            );
            byte[] progressPdf = renderer.renderGoalProgress(adversarialProgress);
            assertValidPdfHeader(progressPdf);

            assertThat(hits.get()).as("local HTTP honeypot must receive ZERO requests").isZero();
            assertThat(extractText(pwnPdf)).doesNotContain(HONEYPOT_SECRET);
            assertThat(extractText(progressPdf)).doesNotContain(HONEYPOT_SECRET);
        } finally {
            honeypot.stop(0);
        }
    }

    @Test
    void enforcesRequiredIdeaFieldsAndExcludesClinicalPrivateNoteComponents() {
        DistrictHeader district = new DistrictHeader("Lansing School District", "33020", "Eastern High School", "01020");
        StudentHeader student = new StudentHeader("Sam", "Rivera", LocalDate.of(2010, 5, 1), "LS-10", "1020304050", "10", 2028, LocalDate.of(2024, 9, 1));

        assertThatThrownBy(() -> new PwnDocument(
                district, student, "PWN-1", "en", LocalDate.of(2026, 10, 1), null, "", "Issuer",
                "   ", "Explanation", "Basis", "Options", "Factors", "Safeguards", "Contacts"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("actionProposedOrRefused");

        assertThatThrownBy(() -> new GoalProgressDocument.GoalProgressLine(
                0, "Math", "Goal text", "Criteria", "SP", "Sufficient", "Data", "Narrative", "1 of 2"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("goalNumber");

        for (Class<?> docType : List.of(PwnDocument.class, GoalProgressDocument.class, GoalProgressDocument.GoalProgressLine.class)) {
            List<String> names = Arrays.stream(docType.getRecordComponents())
                    .map(RecordComponent::getName)
                    .map(String::toLowerCase)
                    .toList();
            assertThat(names)
                    .as("%s must contain zero clinical or psychotherapy note fields", docType.getSimpleName())
                    .noneMatch(n -> n.contains("clinical")
                            || n.contains("psychotherapy")
                            || n.contains("therapy")
                            || n.contains("privatenote")
                            || n.contains("ciphertext"));
        }
    }

    private static PwnDocument sampleEnglishPwn() {
        return pwnWithLocale("en");
    }

    private static PwnDocument pwnWithLocale(String languageCode) {
        return new PwnDocument(
                new DistrictHeader("Ann Arbor Public Schools", "81010", "Pioneer High School", "03069", "601 W Stadium Blvd, Ann Arbor, MI", "(734) 994-2120"),
                new StudentHeader("Liam", "Chen", LocalDate.of(2011, 2, 14), "AA-8832", "5566778899", "09", 2029, LocalDate.of(2025, 8, 26)),
                "PWN-2026-0142",
                languageCode,
                LocalDate.of(2026, 10, 14),
                Instant.parse("2026-10-14T14:30:00Z"),
                "a1b2c3d4e5f60718293a4b5c6d7e8f90123456789abcdef0123456789abcdef0",
                "Sarah Jenkins, M.Ed.",
                "Initiate Specialized Reading Instruction and Speech-Language Consultation per initial IEP.",
                "Multidisciplinary Evaluation Team findings confirmed Specific Learning Disability requiring specialized instruction.",
                "October 2026 MET academic achievement battery and classroom curriculum probes.",
                "Continued general education Tier-2 reading intervention alone was rejected due to insufficient closure of fluency gap.",
                "Parent requested afternoon scheduling to preserve core laboratory science block.",
                "Parents of a child with a disability have protection under IDEA procedural safeguards; copy provided with this notice.",
                "Michigan Alliance for Families (800-552-4821) and District Special Education Desk (734-994-2310)."
        );
    }

    private static GoalProgressDocument sampleEnglishGoalProgress() {
        return goalProgressWithLocale("en");
    }

    private static GoalProgressDocument goalProgressWithLocale(String languageCode) {
        return new GoalProgressDocument(
                new DistrictHeader("Kalamazoo Public Schools", "39010", "Loy Norrix High School", "02249"),
                new StudentHeader("Maya", "Patel", LocalDate.of(2011, 9, 4), "KPS-4401", "8899001122", "09", 2029, LocalDate.of(2025, 8, 26)),
                "IEP",
                "Marking Period 1 (Fall 2026)",
                LocalDate.of(2026, 11, 6),
                "Jordan Alvarez, M.Ed.",
                languageCode,
                List.of(
                        new GoalProgressDocument.GoalProgressLine(
                                1,
                                "Reading Comprehension",
                                "By October 2027, Maya will cite two pieces of textual evidence to support inferences in grade-level informational text.",
                                "90% accuracy across 4 consecutive biweekly probes",
                                "SP",
                                "Sufficient Progress",
                                "82% mean across 4 probes (up from 68% baseline)",
                                "Student independently annotates informational passages and uses structured graphic organizers.",
                                "2 of 3 benchmarks met"
                        ),
                        new GoalProgressDocument.GoalProgressLine(
                                2,
                                "Expressive Language",
                                "By October 2027, Maya will use academic transition vocabulary in oral and written summaries.",
                                "85% rubric mastery across 3 consecutive classroom samples",
                                "MP",
                                "Mastery Achieved",
                                "92% average across last 3 rubric samples",
                                "Goal criteria satisfied; team will review next target at annual review.",
                                "3 of 3 benchmarks met"
                        )
                )
        );
    }

    private static void assertValidPdfHeader(byte[] pdfBytes) {
        assertThat(pdfBytes).isNotNull().hasSizeGreaterThan(100);
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
    }

    private static String extractText(byte[] pdfBytes) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            return extractNormalizedText(doc);
        }
    }

    private static String extractNormalizedText(PDDocument doc) throws IOException {
        return new PDFTextStripper().getText(doc).replaceAll("\\s+", " ").strip();
    }
}
