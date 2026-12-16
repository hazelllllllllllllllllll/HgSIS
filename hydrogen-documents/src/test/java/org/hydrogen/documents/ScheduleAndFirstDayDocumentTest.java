package org.hydrogen.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.text.PDFTextStripper;
import org.hydrogen.documents.FirstDaySheetDocument.FirstDayStudentCard;
import org.hydrogen.documents.StudentSchedulePacketDocument.LayoutMode;
import org.hydrogen.documents.StudentSchedulePacketDocument.ScheduleRow;
import org.hydrogen.documents.StudentSchedulePacketDocument.StudentScheduleCard;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM verification suite for Print Center bulk student schedule packets
 * ({@link StudentSchedulePacketDocument}) and First Day Sheets ({@link FirstDaySheetDocument}).
 */
class ScheduleAndFirstDayDocumentTest {

    private static final String HONEYPOT_SECRET = "PRINT_CENTER_HONEYPOT_SECRET_73194";

    private static final List<String> COPY_HYGIENE_BLOCKLIST = List.of(
            "power" + "school",
            "mis" + "tar",
            "sky" + "ward",
            "infinite " + "campus",
            "syn" + "ergy",
            "aer" + "ies",
            "met" + "ro",
            "share" + "point",
            "off" + "ice",
            "win" + "dows"
    );

    private final PdfDocumentRenderer renderer = new PdfDocumentRenderer();

    @Test
    void rendersMultiStudentSchedulePacketOnePerPageWithBusSummaryAndEmptyScheduleFallback() throws IOException {
        StudentSchedulePacketDocument doc = new StudentSchedulePacketDocument(
                sampleDistrict(),
                "2026-2027",
                "Semester 1",
                LocalDate.of(2026, 8, 28),
                LayoutMode.ONE_PER_PAGE,
                false,
                true,
                List.of(
                        studentCard(101L, "Maya Patel", "MI-1001", "09", "HR 104 - Ms. Rivera", "Jordan Alvarez",
                                "Route 14 - Oak & 3rd (7:18 AM)", "Route 14 - Oak & 3rd (3:22 PM)", sampleRows()),
                        studentCard(102L, "Liam Chen", "MI-1002", "10", "HR 208 - Mr. Brooks", "",
                                "", "", List.of()),
                        studentCard(103L, "Sofia Hernandez", "MI-1003", "11", "HR 310 - Dr. Kim", "Elena Morales",
                                "Route 07 - Maple Stop (7:25 AM)", "Route 07 - Maple Stop (3:30 PM)", sampleRows())
                )
        );

        String xhtml = renderer.renderXhtml(doc);
        assertCleanXhtmlSecurityAndCopy(xhtml);

        byte[] pdfBytes = renderer.renderPdf(doc);
        assertValidPdfHeader(pdfBytes);

        try (PDDocument pdf = Loader.loadPDF(pdfBytes)) {
            assertThat(pdf.getNumberOfPages()).isEqualTo(3);

            String text = extractNormalizedText(pdf);
            assertCleanCopy(text);
            assertThat(text)
                    .containsIgnoringCase("Ann Arbor Public Schools")
                    .contains("Pioneer High School")
                    .contains("2026-2027")
                    .contains("Semester 1")
                    .contains("08/28/2026")
                    .contains("Maya Patel")
                    .contains("MI-1001")
                    .contains("HR 104 - Ms. Rivera")
                    .contains("Jordan Alvarez")
                    .contains("Route 14 - Oak & 3rd (7:18 AM)")
                    .contains("Route 14 - Oak & 3rd (3:22 PM)")
                    .contains("ENG-101")
                    .contains("English 9")
                    .contains("MTH-110")
                    .contains("Algebra I")
                    .contains("Liam Chen")
                    .contains("Schedule not yet assigned")
                    .contains("Sofia Hernandez");

            PDDocumentInformation info = pdf.getDocumentInformation();
            assertThat(info).isNotNull();
            assertThat(info.getCreator()).isEqualTo("Hydrogen SIS");
            assertThat(info.getProducer()).isEqualTo("Hydrogen SIS");
            assertThat(info.getAuthor()).isNullOrEmpty();
        }
    }

    @Test
    void rendersTwoUpSchedulePacketWithCutLineDividerAndHalfPageCount() throws IOException {
        StudentSchedulePacketDocument doc = new StudentSchedulePacketDocument(
                sampleDistrict(),
                "2026-2027",
                "Fall Semester",
                LocalDate.of(2026, 8, 29),
                LayoutMode.TWO_UP,
                false,
                true,
                List.of(
                        studentCard(201L, "Avery Brooks", "AA-2001", "09", "HR 101", "D. Patel",
                                "Route 3A", "Route 3B", sampleRows()),
                        studentCard(202L, "Noah Kim", "AA-2002", "09", "HR 101", "D. Patel",
                                "Route 5A", "Route 5B", sampleRows()),
                        studentCard(203L, "Chloe Ortiz", "AA-2003", "10", "HR 202", "M. Vance",
                                "Route 8A", "Route 8B", sampleRows()),
                        studentCard(204L, "Ethan Ross", "AA-2004", "10", "HR 202", "M. Vance",
                                "Route 9A", "Route 9B", sampleRows())
                )
        );

        String xhtml = renderer.renderXhtml(doc);
        assertCleanXhtmlSecurityAndCopy(xhtml);
        assertThat(xhtml).contains("cut-divider").contains("two-up");

        byte[] pdfBytes = renderer.renderPdf(doc);
        assertValidPdfHeader(pdfBytes);

        try (PDDocument pdf = Loader.loadPDF(pdfBytes)) {
            assertThat(pdf.getNumberOfPages()).isEqualTo(2);

            String text = extractNormalizedText(pdf);
            assertCleanCopy(text);
            assertThat(text)
                    .contains("Avery Brooks")
                    .contains("Noah Kim")
                    .contains("Chloe Ortiz")
                    .contains("Ethan Ross")
                    .containsIgnoringCase("Cut Here")
                    .contains("Half-Sheet Copy");
        }
    }

    @Test
    void rendersHomeroomDistributionCoverSheetsInOnePerPageAndTwoUpModes() throws IOException {
        List<StudentScheduleCard> students = List.of(
                studentCard(301L, "Amara Okafor", "AA-3001", "09", "Room 112 - Ms. Diaz", "Jordan Alvarez", "", "", sampleRows()),
                studentCard(302L, "Benji Park", "AA-3002", "09", "Room 112 - Ms. Diaz", "Jordan Alvarez", "", "", sampleRows()),
                studentCard(303L, "Caleb Wright", "AA-3003", "10", "Room 218 - Mr. Bell", "Elena Morales", "", "", sampleRows())
        );

        StudentSchedulePacketDocument onePerPageWithDividers = new StudentSchedulePacketDocument(
                sampleDistrict(),
                "2026-2027",
                "Semester 1",
                LocalDate.of(2026, 8, 30),
                LayoutMode.ONE_PER_PAGE,
                true,
                false,
                students
        );

        byte[] onePerPagePdf = renderer.renderPdf(onePerPageWithDividers);
        assertValidPdfHeader(onePerPagePdf);
        try (PDDocument pdf = Loader.loadPDF(onePerPagePdf)) {
            // 2 cover sheets + 3 student pages = 5 pages
            assertThat(pdf.getNumberOfPages()).isEqualTo(5);
            String text = extractNormalizedText(pdf);
            assertCleanCopy(text);
            assertThat(text)
                    .contains("HOMEROOM PACKET")
                    .contains("Room 112 - Ms. Diaz")
                    .contains("2 Schedules")
                    .contains("Room 218 - Mr. Bell")
                    .contains("1 Schedule")
                    .contains("Pioneer High School")
                    .contains("Amara Okafor")
                    .contains("Benji Park")
                    .contains("Caleb Wright");
        }

        StudentSchedulePacketDocument twoUpWithDividers = new StudentSchedulePacketDocument(
                sampleDistrict(),
                "2026-2027",
                "Semester 1",
                LocalDate.of(2026, 8, 30),
                LayoutMode.TWO_UP,
                true,
                false,
                students
        );

        byte[] twoUpPdf = renderer.renderPdf(twoUpWithDividers);
        assertValidPdfHeader(twoUpPdf);
        try (PDDocument pdf = Loader.loadPDF(twoUpPdf)) {
            // Cover HR112 (1) + 2-up pair HR112 (1) + Cover HR218 (1) + 1 card HR218 (1) = 4 pages
            assertThat(pdf.getNumberOfPages()).isEqualTo(4);
            String text = extractNormalizedText(pdf);
            assertCleanCopy(text);
            assertThat(text)
                    .contains("HOMEROOM PACKET")
                    .contains("2-Up Half-Sheet")
                    .contains("Room 112 - Ms. Diaz")
                    .contains("Room 218 - Mr. Bell");
        }
    }

    @Test
    void rendersFirstDaySheetForProvisionedAndPreProvisionedStudentsWithLoginGuideAndMobileAppBox() throws IOException {
        FirstDaySheetDocument doc = new FirstDaySheetDocument(
                sampleDistrict(),
                "2026-2027",
                "Fall Semester",
                LocalDate.of(2026, 9, 1),
                "",
                "Welcome back Pioneers! Please keep this sheet in your folder for your first week of classes.",
                "https://portal.a2schools.example",
                "(734) 994-2120",
                "(734) 994-2125",
                "",
                "",
                true,
                true,
                true,
                true,
                List.of(
                        new FirstDayStudentCard(
                                401L,
                                "Maya Patel",
                                "Student Number",
                                "AA-4001",
                                "09",
                                "Pioneer High School",
                                "HR 104 - Ms. Rivera",
                                "Jordan Alvarez",
                                "Route 14 - Oak & 3rd (7:18 AM)",
                                "Route 14 - Oak & 3rd (3:22 PM)",
                                "maya.patel@students.a2schools.example",
                                true,
                                sampleRows()
                        ),
                        new FirstDayStudentCard(
                                402L,
                                "Marcus Holloway",
                                "Student Number",
                                "AA-4002",
                                "09",
                                "Pioneer High School",
                                "HR 108 - Mr. Nguyen",
                                "Jordan Alvarez",
                                "",
                                "",
                                "",
                                false,
                                List.of()
                        )
                )
        );

        String xhtml = renderer.renderXhtml(doc);
        assertCleanXhtmlSecurityAndCopy(xhtml);
        assertThat(xhtml).doesNotContain("<a href=").doesNotContain("<img ");

        byte[] pdfBytes = renderer.renderPdf(doc);
        assertValidPdfHeader(pdfBytes);

        try (PDDocument pdf = Loader.loadPDF(pdfBytes)) {
            assertThat(pdf.getNumberOfPages()).isEqualTo(2);

            String text = extractNormalizedText(pdf);
            assertCleanCopy(text);
            assertThat(text)
                    .contains("Welcome to School")
                    .contains("First Day Sheet")
                    .contains("Welcome back Pioneers!")
                    .contains("Maya Patel")
                    .contains("AA-4001")
                    .containsIgnoringCase("Student Number")
                    .contains("HR 104 - Ms. Rivera")
                    .contains("Jordan Alvarez")
                    .contains("Route 14 - Oak & 3rd (7:18 AM)")
                    .contains("ENG-101")
                    .contains("English 9")
                    .containsIgnoringCase("How to Log In to the Portal")
                    .contains("https://portal.a2schools.example")
                    .contains("maya.patel@students.a2schools.example")
                    .contains("Enter the 6-digit sign-in code emailed to you.")
                    .contains("Passkey (Face ID, Touch ID, or device PIN)")
                    .contains("Hydrogen Mobile App")
                    .containsIgnoringCase("Coming Soon")
                    .contains("iOS App Store")
                    .contains("Google Play")
                    .contains("Add to Home Screen")
                    .contains("Marcus Holloway")
                    .contains("Your student account will be activated soon")
                    .contains("Schedule not yet assigned")
                    .contains("(734) 994-2120")
                    .contains("(734) 994-2125")
                    .contains("09/01/2026")
                    .contains("No confidential medical, special program, or meal status information is printed on this sheet.");

            PDDocumentInformation info = pdf.getDocumentInformation();
            assertThat(info).isNotNull();
            assertThat(info.getCreator()).isEqualTo("Hydrogen SIS");
            assertThat(info.getProducer()).isEqualTo("Hydrogen SIS");
        }
    }

    @Test
    void escapesScriptAndHtmlPayloadsAndMakesZeroExternalNetworkCalls() throws IOException {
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
            String probeUrl = "http://127.0.0.1:" + honeypot.getAddress().getPort() + "/ssrf";
            String xssPayload = "<script>alert('xss')</script><img src=\"" + probeUrl + "\"/> & \"quoted\"\u0000\u0007\u000B\u001F";

            DistrictHeader adversarialDistrict = new DistrictHeader(
                    "North <District> & Schools", "81010", "Central 'High' " + xssPayload, "01001"
            );

            StudentSchedulePacketDocument adversarialSchedule = new StudentSchedulePacketDocument(
                    adversarialDistrict,
                    "2026-2027",
                    "Term <1>",
                    LocalDate.of(2026, 9, 2),
                    LayoutMode.ONE_PER_PAGE,
                    true,
                    true,
                    List.of(studentCard(
                            501L,
                            "Alex O'Connor " + xssPayload,
                            "ID <Label>",
                            "ID&123",
                            "09",
                            "School <A>",
                            "HR <101>",
                            "Counselor & Co.",
                            "AM <Bus> " + probeUrl,
                            "PM <Bus>",
                            List.of(new ScheduleRow("1", "8:00-8:50", "CS<1>", "Intro & Logic " + xssPayload, "01", "Ms. <T>", "Rm 1", "M-F"))
                    ))
            );

            String schedXhtml = renderer.renderXhtml(adversarialSchedule);
            assertThat(schedXhtml)
                    .doesNotContain("<script>")
                    .doesNotContain("<img src=")
                    .doesNotContain("\u0000")
                    .doesNotContain("\u0007")
                    .doesNotContain("\u000B")
                    .doesNotContain("\u001F")
                    .contains("&lt;script&gt;alert(&#39;xss&#39;)&lt;/script&gt;");

            byte[] schedPdf = renderer.renderPdf(adversarialSchedule);
            assertValidPdfHeader(schedPdf);

            FirstDaySheetDocument adversarialFirstDay = new FirstDaySheetDocument(
                    adversarialDistrict,
                    "2026-2027",
                    "Fall <1>",
                    LocalDate.of(2026, 9, 2),
                    "Welcome " + xssPayload,
                    "Message " + xssPayload,
                    probeUrl,
                    "555-0100",
                    "555-0101",
                    "App " + xssPayload,
                    "Body " + xssPayload,
                    true,
                    true,
                    true,
                    true,
                    List.of(new FirstDayStudentCard(
                            502L,
                            "Sam " + xssPayload,
                            "Local <ID>",
                            "999",
                            "10",
                            "Central High",
                            "HR <2>",
                            "Advisor <B>",
                            "AM " + xssPayload,
                            "PM " + xssPayload,
                            "sam+" + xssPayload + "@school.example",
                            true,
                            List.of(new ScheduleRow("1", "8:00", "MTH", "Math " + xssPayload, "02", "Mr. X", "204", "M-F"))
                    ))
            );

            String firstDayXhtml = renderer.renderXhtml(adversarialFirstDay);
            assertThat(firstDayXhtml)
                    .doesNotContain("<script>")
                    .doesNotContain("<img src=")
                    .doesNotContain("data:")
                    .contains("&lt;script&gt;");

            byte[] firstDayPdf = renderer.renderPdf(adversarialFirstDay);
            assertValidPdfHeader(firstDayPdf);

            assertThat(hits.get()).as("local HTTP honeypot must receive ZERO requests").isZero();
            assertThat(extractText(schedPdf)).doesNotContain(HONEYPOT_SECRET).contains("<script>alert('xss')</script>");
            assertThat(extractText(firstDayPdf)).doesNotContain(HONEYPOT_SECRET).contains("<script>alert('xss')</script>");
        } finally {
            honeypot.stop(0);
        }
    }

    @Test
    void validatesRequiredFieldsAndDefensivelyCopiesLists() {
        DistrictHeader district = sampleDistrict();
        LocalDate date = LocalDate.of(2026, 9, 1);

        assertThatThrownBy(() -> new StudentSchedulePacketDocument(null, "2026-2027", "S1", date, LayoutMode.ONE_PER_PAGE, false, false, List.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new StudentSchedulePacketDocument(district, "2026-2027", "S1", null, LayoutMode.ONE_PER_PAGE, false, false, List.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new StudentSchedulePacketDocument(district, "2026-2027", "S1", date, null, false, false, List.of()))
                .isInstanceOf(NullPointerException.class);

        assertThatThrownBy(() -> new FirstDaySheetDocument(null, "2026-2027", "S1", date, "", "", "", "", "", "", "", true, false, true, true, List.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new FirstDaySheetDocument(district, "2026-2027", "S1", null, "", "", "", "", "", "", "", true, false, true, true, List.of()))
                .isInstanceOf(NullPointerException.class);

        List<ScheduleRow> mutableRows = new ArrayList<>(sampleRows());
        StudentScheduleCard card = studentCard(1L, "Test Student", "ID", "1", "09", "High", "HR1", "", "", "", mutableRows);
        List<StudentScheduleCard> mutableCards = new ArrayList<>(List.of(card));
        StudentSchedulePacketDocument packet = new StudentSchedulePacketDocument(
                district, "2026-2027", "S1", date, LayoutMode.ONE_PER_PAGE, false, false, mutableCards
        );
        mutableRows.clear();
        mutableCards.clear();

        assertThat(card.rows()).hasSize(4);
        assertThat(packet.students()).hasSize(1);
    }

    private static DistrictHeader sampleDistrict() {
        return new DistrictHeader(
                "Ann Arbor Public Schools",
                "81010",
                "Pioneer High School",
                "03069",
                "601 W Stadium Blvd, Ann Arbor, MI 48103",
                "(734) 994-2120"
        );
    }

    private static List<ScheduleRow> sampleRows() {
        return List.of(
                new ScheduleRow("1", "07:45 - 08:40", "ENG-101", "English 9", "02", "Ms. Rivera", "104", "M-F"),
                new ScheduleRow("2", "08:47 - 09:42", "MTH-110", "Algebra I", "05", "Mr. Lindqvist", "212", "M-F"),
                new ScheduleRow("3", "09:49 - 10:44", "SCI-105", "Biology", "01", "Dr. Chen", "Lab 3B", "M-F"),
                new ScheduleRow("4", "10:51 - 11:46", "SOC-102", "World History", "03", "Ms. Bennett", "118", "M-F")
        );
    }

    private static StudentScheduleCard studentCard(
            long id,
            String name,
            String localId,
            String grade,
            String homeroom,
            String counselor,
            String amBus,
            String pmBus,
            List<ScheduleRow> rows) {
        return studentCard(id, name, "Student ID", localId, grade, "Pioneer High School", homeroom, counselor, amBus, pmBus, rows);
    }

    private static StudentScheduleCard studentCard(
            long id,
            String name,
            String localIdLabel,
            String localId,
            String grade,
            String schoolName,
            String homeroom,
            String counselor,
            String amBus,
            String pmBus,
            List<ScheduleRow> rows) {
        return new StudentScheduleCard(id, name, localIdLabel, localId, grade, schoolName, homeroom, counselor, amBus, pmBus, rows);
    }

    private static void assertCleanXhtmlSecurityAndCopy(String xhtml) {
        assertThat(xhtml)
                .doesNotContain("data:")
                .doesNotContain("file://")
                .doesNotContain("@import")
                .doesNotContain("url(");
        assertCleanCopy(xhtml);
    }

    private static void assertCleanCopy(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String banned : COPY_HYGIENE_BLOCKLIST) {
            assertThat(lower)
                    .as("rendered output must never contain banned term '%s'", banned)
                    .doesNotContain(banned);
        }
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
