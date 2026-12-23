package org.hydrogen.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.text.PDFTextStripper;
import org.hydrogen.documents.PdfUaTagger.PdfUaInspection;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM verification suite for Arabic ({@code ar}, RTL cursive joining/ligatures), Bengali
 * ({@code bn}, conjuncts and vowel signs), English ({@code en}), and Spanish ({@code es})
 * zero-egress OpenType PDF rendering and PDF/UA-1 (ISO 14289-1) accessibility tagging.
 */
class MultilingualPdfShapingAndPdfUaTest {

    private static final String HONEYPOT_SECRET = "MULTILINGUAL_SSRF_SECRET_90210";

    private final PdfDocumentRenderer renderer = new PdfDocumentRenderer();

    @Test
    void bundledOflFontsExistWithValidTrueTypeHeadersGsubTablesAndCompositeCmapCoverage() throws IOException {
        for (String resource : MultilingualFontRegistry.bundledOflFontResources()) {
            try (InputStream in = MultilingualFontRegistry.class.getResourceAsStream(resource)) {
                assertThat(in).as("bundled OFL font %s must exist on classpath", resource).isNotNull();
                byte[] bytes = in.readAllBytes();
                assertThat(bytes.length).as("bundled OFL font %s must exceed 50 KB", resource).isGreaterThan(50_000);
                boolean isTtf = bytes[0] == 0x00 && bytes[1] == 0x01 && bytes[2] == 0x00 && bytes[3] == 0x00;
                boolean isOtf = bytes[0] == 'O' && bytes[1] == 'T' && bytes[2] == 'T' && bytes[3] == 'O';
                assertThat(isTtf || isOtf).as("valid TrueType/OpenType magic for %s", resource).isTrue();
            }
            assertThat(MultilingualFontRegistry.hasOpenTypeGsubTable(resource))
                    .as("OpenType GSUB table present in %s", resource)
                    .isTrue();
        }

        try (InputStream lic = MultilingualFontRegistry.class.getResourceAsStream(
                MultilingualFontRegistry.OFL_LICENSE_RESOURCE)) {
            assertThat(lic).isNotNull();
            String licenseText = new String(lic.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(licenseText).contains("SIL OPEN FONT LICENSE");
        }

        // Composite CMAP covers Latin, Arabic (base + Presentation Forms-B ligatures), and Bengali (consonants + virama + matras).
        assertThat(MultilingualFontRegistry.hasGlyph('A')).isTrue();
        assertThat(MultilingualFontRegistry.hasGlyph(0x0627)).isTrue(); // Arabic Alef
        assertThat(MultilingualFontRegistry.hasGlyph(0x0644)).isTrue(); // Arabic Lam
        assertThat(MultilingualFontRegistry.hasGlyph(0xFEFB)).isTrue(); // Arabic Lam-Alef ligature
        assertThat(MultilingualFontRegistry.hasGlyph(0x0995)).isTrue(); // Bengali Ka
        assertThat(MultilingualFontRegistry.hasGlyph(0x09CD)).isTrue(); // Bengali Virama (Hasant)
        assertThat(MultilingualFontRegistry.hasGlyph(0x09BF)).isTrue(); // Bengali Vowel Sign I

        // Unbundled scripts / emoji remain fail-closed.
        assertThat(MultilingualFontRegistry.hasGlyph(0x4E2D)).isFalse(); // CJK
        assertThat(MultilingualFontRegistry.hasGlyph(0x1F393)).isFalse(); // Graduation cap emoji
    }

    @Test
    void rendersArabicRtlReportCardTranscriptNoticesAndMailMergeLettersWithPdfUa1AndZeroTofu() throws IOException {
        DistrictHeader arabicDistrict = new DistrictHeader(
                "مدارس ديربورن العامة", "82030", "مدرسة فوردسون الثانوية", "01285");
        StudentHeader arabicStudent = new StudentHeader(
                "ليلى", "المنصور", LocalDate.of(2010, 4, 15),
                "DB-4410", "8822110099", "10", 2028, LocalDate.of(2024, 9, 3));

        // 1. Arabic Report Card
        ReportCardDocument reportCard = new ReportCardDocument(
                arabicDistrict,
                arabicStudent,
                "2026-2027",
                "الفصل الدراسي الأول",
                LocalDate.of(2027, 1, 22),
                List.of(new ReportCardDocument.CourseGradeRow(
                        "1", "MATH-201", "الرياضيات المتقدمة والجبر", "الأستاذ كريم حداد",
                        "A", new BigDecimal("96.50"), new BigDecimal("0.50"), 0, 0,
                        "أداء متميز في حل المسائل التحليلية والمشاركة الصفية."
                )),
                new ReportCardDocument.AttendanceSummary(
                        new BigDecimal("90.0"), new BigDecimal("89.0"), new BigDecimal("1.0"), 0, 1, 0),
                new ReportCardDocument.GpaHonorSummary(
                        new BigDecimal("3.950"), new BigDecimal("4.150"),
                        new BigDecimal("3.900"), new BigDecimal("4.080"),
                        "لوحة الشرف الممتازة"),
                "السلام عليكم ورحمة الله وبركاته. نرحب بأولياء الأمور في اجتماعات الفصل الأول."
        );

        String rcXhtml = renderer.renderXhtml(reportCard, "ar");
        assertThat(rcXhtml)
                .contains("lang=\"ar\" dir=\"rtl\"")
                .contains("<h1 class=\"masthead-district\">")
                .contains("<h2 class=\"section-heading\">")
                .contains("<th scope=\"col\"");

        byte[] rcPdf = renderer.renderPdf(reportCard, "ar");
        assertValidPdfUa(rcPdf, "ar", "R2L", "بطاقة تقرير درجات الطالب");
        String rcText = extractNormalizedText(rcPdf);
        assertThat(rcText)
                .doesNotContain("#")
                .contains("MATH-201")
                .contains("96.50")
                .contains("3.950");

        // 2. Arabic Official Transcript
        TranscriptDocument transcript = new TranscriptDocument(
                arabicDistrict,
                arabicStudent,
                true,
                LocalDate.of(2026, 12, 15),
                List.of(new TranscriptDocument.TermBlock(
                        "2025-2026",
                        "الفصل الأول",
                        "مدرسة فوردسون الثانوية",
                        new BigDecimal("3.950"),
                        List.of(new TranscriptDocument.CourseRow(
                                "SCI-301", "03051", "العلوم الطبيعية والأحياء", "Honors",
                                "A", new BigDecimal("4.500"), new BigDecimal("0.50"), new BigDecimal("0.50"),
                                List.of("ملاحظة معتمدة")
                        ))
                )),
                new TranscriptDocument.GpaSummary(
                        new BigDecimal("3.950"), new BigDecimal("4.150"),
                        new BigDecimal("12.00"), new BigDecimal("12.00"), 24),
                null,
                List.of(),
                new TranscriptDocument.RegistrarSignatureBlock(
                        "سارة ناصر", "مسجل المدرسة", LocalDate.of(2026, 12, 15), "VER-AR-2026")
        );

        String trXhtml = renderer.renderXhtml(transcript, "ar");
        assertThat(trXhtml)
                .contains("lang=\"ar\" dir=\"rtl\"")
                .contains("34 CFR 99.33");
        byte[] trPdf = renderer.renderPdf(transcript, "ar");
        assertValidPdfUa(trPdf, "ar", "R2L", "السجل الأكاديمي الرسمي");
        assertThat(extractNormalizedText(trPdf))
                .doesNotContain("#")
                .contains("SCI-301")
                .contains("VER-AR-2026")
                .contains("34 CFR 99.33");

        // 3. Arabic PWN & Goal Progress Notices
        PwnDocument arabicPwn = new PwnDocument(
                arabicDistrict, arabicStudent, "PWN-AR-2026-01", "ar",
                LocalDate.of(2026, 11, 10), Instant.parse("2026-11-10T15:00:00Z"),
                "abcdef0123456789", "الأستاذة نادية خليل",
                "الموافقة على تقديم خدمات الدعم اللغوي والتعليم المتخصص.",
                "أظهرت نتائج التقييم الأكاديمي الحاجة إلى دعم القراءة المكثف.",
                "اختبارات القراءة المعيارية وملاحظات المعلم في الصف.",
                "تم رفض الاكتفاء بالدعم العام لعدم كفاية التقدم.",
                "توفير مترجم عربي معتمد في جميع اجتماعات الفريق.",
                "يتمتع أولياء الأمور بكافة حقوق الضمانات الإجرائية بموجب القانون.",
                "يمكن التواصل مع قسم التربية الخاصة على الرقم 313-555-0190."
        );
        String pwnXhtml = renderer.renderXhtml(arabicPwn);
        assertThat(pwnXhtml).contains("lang=\"ar\" dir=\"rtl\"");
        byte[] pwnPdf = renderer.renderPwn(arabicPwn);
        assertValidPdfUa(pwnPdf, "ar", "R2L", "إشعار خطي مسبق");
        assertThat(extractNormalizedText(pwnPdf)).doesNotContain("#").contains("PWN-AR-2026-01");

        GoalProgressDocument arabicProgress = new GoalProgressDocument(
                arabicDistrict, arabicStudent, "IEP", "الفصل الأول 2026",
                LocalDate.of(2026, 11, 15), "نادية خليل", "ar-SA",
                List.of(new GoalProgressDocument.GoalProgressLine(
                        1, "فهم المقروء",
                        "ستقرأ الطالبة النصوص العلمية وتستخرج الأدلة بدقة 90%.",
                        "90% في أربع تقييمات متتالية",
                        "SP", "تقدم كافٍ", "متوسط 85% في التقييمات الأسبوعية",
                        "تظهر الطالبة تحسنًا مستمرًا في المفردات الأكاديمية.",
                        "تحقيق هدفين من أصل ثلاثة"
                ))
        );
        byte[] progressPdf = renderer.renderGoalProgress(arabicProgress);
        assertValidPdfUa(progressPdf, "ar-SA", "R2L", "تقرير تقدم الأهداف (IEP)");
        assertThat(extractNormalizedText(progressPdf)).doesNotContain("#");

        // 4. Arabic Mail-Merge Letter
        MailMergeLettersDocument arabicLetters = new MailMergeLettersDocument(
                "مدارس ديربورن العامة",
                "مدرسة فوردسون الثانوية",
                List.of("13800 Ford Rd, Dearborn, MI 48126"),
                LocalDate.of(2026, 10, 12),
                "د. طارق المنصور",
                "مدير المدرسة",
                List.of(new MailMergeLettersDocument.LetterPage(
                        "أسرة الطالبة ليلى المنصور",
                        "1245 Michigan Ave",
                        "Dearborn, MI 48126",
                        "DB-4410",
                        "دعوة إلى اجتماع أولياء الأمور والمعلمين",
                        List.of(
                                "السلام عليكم ورحمة الله وبركاته،",
                                "يسعدنا دعوتكم لحضور اجتماع متابعة التقدم الأكاديمي للفصل الدراسي الأول."
                        )
                ))
        );
        byte[] lettersPdf = renderer.renderPdf(arabicLetters, "ar");
        assertValidPdfUa(lettersPdf, "ar", "R2L", "دعوة إلى اجتماع أولياء الأمور والمعلمين");
        assertThat(extractNormalizedText(lettersPdf)).doesNotContain("#").contains("DB-4410");
    }

    @Test
    void rendersBengaliReportCardTranscriptNoticesAndMailMergeLettersWithPdfUa1AndZeroTofu() throws IOException {
        DistrictHeader bengaliDistrict = new DistrictHeader(
                "হ্যামট্রাম্যাক পাবলিক স্কুলস", "82060", "হ্যামট্রাম্যাক হাই স্কুল", "01564");
        StudentHeader bengaliStudent = new StudentHeader(
                "তানভীর", "আহমেদ", LocalDate.of(2011, 2, 18),
                "HM-7721", "9944332211", "09", 2029, LocalDate.of(2025, 9, 2));

        // 1. Bengali Report Card (conjuncts: শিক্ষার্থী, বিজ্ঞান, শ্রেণি, মন্তব্য, সম্মাননা)
        ReportCardDocument reportCard = new ReportCardDocument(
                bengaliDistrict,
                bengaliStudent,
                "2026-2027",
                "প্রথম সেমিস্টার",
                LocalDate.of(2027, 1, 22),
                List.of(new ReportCardDocument.CourseGradeRow(
                        "2", "SCI-101", "বিজ্ঞান ও পরীক্ষাগার চর্চা", "জনাব রফিকুল ইসলাম",
                        "A", new BigDecimal("94.25"), new BigDecimal("0.50"), 1, 0,
                        "শিক্ষার্থী শ্রেণিকক্ষে নিয়মিত ও মনোযোগী; যুক্তাক্ষর ও বিশ্লেষণে দক্ষ।"
                )),
                new ReportCardDocument.AttendanceSummary(
                        new BigDecimal("90.0"), new BigDecimal("88.5"), new BigDecimal("1.5"), 0, 1, 0),
                new ReportCardDocument.GpaHonorSummary(
                        new BigDecimal("3.880"), new BigDecimal("4.020"),
                        new BigDecimal("3.850"), new BigDecimal("3.990"),
                        "অধ্যক্ষের সম্মাননা তালিকা"),
                "আগামী সপ্তাহে অভিভাবক-শিক্ষক সাক্ষাৎকার অনুষ্ঠিত হবে।"
        );

        String rcXhtml = renderer.renderXhtml(reportCard, "bn");
        assertThat(rcXhtml)
                .contains("lang=\"bn\" dir=\"ltr\"")
                .contains("<h1 class=\"masthead-district\">")
                .contains("<h2 class=\"section-heading\">")
                .contains("<th scope=\"col\"");

        byte[] rcPdf = renderer.renderPdf(reportCard, "bn");
        assertValidPdfUa(rcPdf, "bn", "L2R", "শিক্ষার্থীর ফলাফল বিবরণী");
        assertThat(extractNormalizedText(rcPdf))
                .doesNotContain("#")
                .contains("SCI-101")
                .contains("94.25")
                .contains("3.880");

        // 2. Bengali Official Transcript
        TranscriptDocument transcript = new TranscriptDocument(
                bengaliDistrict,
                bengaliStudent,
                true,
                LocalDate.of(2026, 12, 15),
                List.of(new TranscriptDocument.TermBlock(
                        "2025-2026",
                        "প্রথম সেমিস্টার",
                        "হ্যামট্রাম্যাক হাই স্কুল",
                        new BigDecimal("3.880"),
                        List.of(new TranscriptDocument.CourseRow(
                                "MTH-110", "02052", "বীজগণিত ও জ্যামিতি", "Standard",
                                "A", new BigDecimal("4.000"), new BigDecimal("0.50"), new BigDecimal("0.50"),
                                List.of("সফলভাবে সম্পন্ন")
                        ))
                )),
                new TranscriptDocument.GpaSummary(
                        new BigDecimal("3.880"), new BigDecimal("4.020"),
                        new BigDecimal("6.00"), new BigDecimal("6.00"), 12),
                null,
                List.of(),
                new TranscriptDocument.RegistrarSignatureBlock(
                        "নাসরিন আক্তার", "বিদ্যালয় নিবন্ধক", LocalDate.of(2026, 12, 15), "VER-BN-2026")
        );

        byte[] trPdf = renderer.renderPdf(transcript, "bn");
        assertValidPdfUa(trPdf, "bn", "L2R", "আনুষ্ঠানিক শিক্ষাগত নম্বরপত্র");
        assertThat(extractNormalizedText(trPdf))
                .doesNotContain("#")
                .contains("MTH-110")
                .contains("VER-BN-2026")
                .contains("34 CFR 99.33");

        // 3. Bengali PWN & Goal Progress Notices
        PwnDocument bengaliPwn = new PwnDocument(
                bengaliDistrict, bengaliStudent, "PWN-BN-2026-02", "bn",
                LocalDate.of(2026, 11, 12), Instant.parse("2026-11-12T16:00:00Z"),
                "0123456789abcdef", "ফারহানা রহমান",
                "বিশেষায়িত পঠন সহায়তা ও ভাষা উন্নয়ন কার্যক্রম শুরু করার প্রস্তাব।",
                "মূল্যায়ন দলের প্রতিবেদনে পঠন দক্ষতায় অতিরিক্ত সহায়তার প্রয়োজন প্রমাণিত হয়েছে।",
                "শ্রেণিকক্ষের পর্যবেক্ষণ, পাঠ্যক্রম ভিত্তিক পরীক্ষা এবং মূল্যায়ন প্রতিবেদন।",
                "শুধুমাত্র সাধারণ শ্রেণিকক্ষ সহায়তা পর্যাপ্ত অগ্রগতি না দেওয়ায় প্রত্যাখ্যাত হয়েছে।",
                "সব সভায় বাংলা দোভাষী নিশ্চিত করা হবে।",
                "অভিভাবকগণের পদ্ধতিগত সুরক্ষা অধিকার সংরক্ষিত রয়েছে।",
                "সহায়তার জন্য বিশেষ শিক্ষা দপ্তরে যোগাযোগ করুন।"
        );
        byte[] pwnPdf = renderer.renderPwn(bengaliPwn);
        assertValidPdfUa(pwnPdf, "bn", "L2R", "পূর্ব লিখিত বিজ্ঞপ্তি");
        assertThat(extractNormalizedText(pwnPdf)).doesNotContain("#").contains("PWN-BN-2026-02");

        GoalProgressDocument bengaliProgress = new GoalProgressDocument(
                bengaliDistrict, bengaliStudent, "IEP", "প্রথম পর্ব ২০২৬",
                LocalDate.of(2026, 11, 18), "ফারহানা রহমান", "bn-BD",
                List.of(new GoalProgressDocument.GoalProgressLine(
                        1, "পঠন বোধগম্যতা",
                        "শিক্ষার্থী তথ্যমূলক অনুচ্ছেদ পড়ে মূলভাব ও দুটি প্রমাণ চিহ্নিত করবে।",
                        "টানা চারটি পরীক্ষায় ৮৫% সঠিকতা",
                        "SP", "পর্যাপ্ত অগ্রগতি", "চারটি পরীক্ষায় গড় ৮২%",
                        "নিয়মিত অনুশীলনে শব্দভাণ্ডার ও পাঠোদ্ধারে উল্লেখযোগ্য উন্নতি হয়েছে।",
                        "৩টি ধাপের মধ্যে ২টি অর্জিত"
                ))
        );
        byte[] progressPdf = renderer.renderGoalProgress(bengaliProgress);
        assertValidPdfUa(progressPdf, "bn-BD", "L2R", "লক্ষ্যমাত্রা অগ্রগতি প্রতিবেদন (IEP)");
        assertThat(extractNormalizedText(progressPdf)).doesNotContain("#");

        // 4. Bengali Mail-Merge Letter
        MailMergeLettersDocument bengaliLetters = new MailMergeLettersDocument(
                "হ্যামট্রাম্যাক পাবলিক স্কুলস",
                "হ্যামট্রাম্যাক হাই স্কুল",
                List.of("11410 Charest St, Hamtramck, MI 48212"),
                LocalDate.of(2026, 10, 15),
                "মোহাম্মদ করিম",
                "প্রধান শিক্ষক",
                List.of(new MailMergeLettersDocument.LetterPage(
                        "তানভীর আহমেদের অভিভাবক",
                        "2210 Joseph Campau Ave",
                        "Hamtramck, MI 48212",
                        "HM-7721",
                        "অভিভাবক-শিক্ষক সভার আমন্ত্রণপত্র",
                        List.of(
                                "প্রিয় অভিভাবক,",
                                "আপনার সন্তানের শিক্ষাগত অগ্রগতি আলোচনার জন্য আমাদের বিদ্যালয়ে সাদর আমন্ত্রণ জানাচ্ছি।"
                        )
                ))
        );
        byte[] lettersPdf = renderer.renderPdf(bengaliLetters, "bn");
        assertValidPdfUa(lettersPdf, "bn", "L2R", "অভিভাবক-শিক্ষক সভার আমন্ত্রণপত্র");
        assertThat(extractNormalizedText(lettersPdf)).doesNotContain("#").contains("HM-7721");
    }

    @Test
    void rendersEnglishAndSpanishDocumentsWithFullPdfUa1StructureAndMetadata() throws IOException {
        DistrictHeader district = new DistrictHeader(
                "Ann Arbor Public Schools", "81010", "Pioneer High School", "03069");
        StudentHeader student = new StudentHeader(
                "Elena", "Morales", LocalDate.of(2010, 3, 22),
                "AA-2028", "9012345678", "11", 2028, LocalDate.of(2024, 9, 3));

        ReportCardDocument rc = new ReportCardDocument(
                district, student, "2026-2027", "Semester 1", LocalDate.of(2027, 1, 22),
                List.of(new ReportCardDocument.CourseGradeRow(
                        "1", "ENG-301", "American Literature", "Ms. Diaz",
                        "A", new BigDecimal("95.00"), new BigDecimal("0.50"), 0, 0, "Strong writing.")),
                new ReportCardDocument.AttendanceSummary(
                        new BigDecimal("90.0"), new BigDecimal("90.0"), BigDecimal.ZERO, 0, 0, 0),
                new ReportCardDocument.GpaHonorSummary(
                        new BigDecimal("4.000"), new BigDecimal("4.200"),
                        new BigDecimal("3.950"), new BigDecimal("4.100"), "High Honor Roll"),
                ""
        );

        byte[] enPdf = renderer.renderPdf(rc, "en");
        assertValidPdfUa(enPdf, "en-US", "L2R", "Student Report Card");

        byte[] esPdf = renderer.renderPdf(rc, "es");
        assertValidPdfUa(esPdf, "es", "L2R", "Boletín de Calificaciones");
        assertThat(extractNormalizedText(esPdf))
                .contains("BOLETÍN DE CALIFICACIONES")
                .containsIgnoringCase("Resumen de Asistencia")
                .doesNotContain("#");
    }

    @Test
    void failsClosedOnUnbundledCjkEmojiAndUnsupportedLocalesAndBlocksSsrfAndXxe() throws IOException {
        // 1. Fail-closed on CJK & emoji (never silently substitute '#')
        String cjkXhtml = "<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">"
                + "<head><title>CJK</title></head><body><p>中文テスト</p></body></html>";
        assertThatThrownBy(() -> renderer.renderRawXhtmlForTesting(cjkXhtml, "CJK"))
                .isInstanceOf(DocumentRenderException.class)
                .hasMessageContaining("Unrepresentable Unicode character");

        String emojiXhtml = "<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">"
                + "<head><title>Emoji</title></head><body><p>Graduate 🎓</p></body></html>";
        assertThatThrownBy(() -> renderer.renderRawXhtmlForTesting(emojiXhtml, "Emoji"))
                .isInstanceOf(DocumentRenderException.class)
                .hasMessageContaining("Unrepresentable Unicode character");

        // 2. Fail-closed on unsupported locales
        ReportCardDocument dummyRc = new ReportCardDocument(
                new DistrictHeader("District", "1", "School", "1"),
                new StudentHeader("A", "B", LocalDate.of(2010, 1, 1), "1", "1", "10", 2028, LocalDate.of(2024, 9, 1)),
                "2026-2027", "S1", LocalDate.of(2027, 1, 1), List.of(),
                new ReportCardDocument.AttendanceSummary(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, 0, 0, 0),
                new ReportCardDocument.GpaHonorSummary(null, null, null, null, ""),
                ""
        );
        assertThatThrownBy(() -> renderer.renderPdf(dummyRc, "zh"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'en', 'es', 'ar', 'bn'");

        // 3. SSRF & XXE remain unconditionally blocked under multilingual + PDF/UA-1 rendering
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
            String localUrl = "http://127.0.0.1:" + honeypot.getAddress().getPort() + "/ssrf";
            String ssrfArabicXhtml = """
                    <html xmlns="http://www.w3.org/1999/xhtml" lang="ar" dir="rtl">
                    <head>
                      <title>اختبار الأمان</title>
                      <link rel="stylesheet" type="text/css" href="%s/evil.css" />
                    </head>
                    <body>
                      <h1>اختبار الأمان</h1>
                      <p>نص عربي آمن مع نص بنغالي: বাংলা</p>
                      <img src="%s/pixel.png" alt="blocked" />
                      <img src="http://169.254.169.254/latest/meta-data/" alt="imds" />
                      <img src="file:///etc/passwd" alt="file" />
                    </body>
                    </html>
                    """.formatted(localUrl, localUrl);

            byte[] pdfBytes = renderer.renderRawXhtmlForTesting(ssrfArabicXhtml, "اختبار الأمان");
            assertThat(hits.get()).as("SSRF honeypot must receive ZERO requests").isZero();
            assertValidPdfUa(pdfBytes, "ar", "R2L", "اختبار الأمان");
            assertThat(extractNormalizedText(pdfBytes)).doesNotContain(HONEYPOT_SECRET).doesNotContain("#");

            String xxeArabic = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <!DOCTYPE html [<!ENTITY ssrf SYSTEM "%s/xxe">]>
                    <html xmlns="http://www.w3.org/1999/xhtml" lang="ar" dir="rtl">
                    <head><title>XXE</title></head>
                    <body><p>&ssrf;</p></body>
                    </html>
                    """.formatted(localUrl);
            assertThatThrownBy(() -> renderer.renderRawXhtmlForTesting(xxeArabic, "XXE"))
                    .isInstanceOf(DocumentRenderException.class);
            assertThat(hits.get()).as("XXE honeypot must receive ZERO requests").isZero();
        } finally {
            honeypot.stop(0);
        }
    }

    private static void assertValidPdfUa(
            byte[] pdfBytes, String expectedLang, String expectedDirection, String expectedTitle) throws IOException {
        assertThat(pdfBytes).isNotNull().hasSizeGreaterThan(200);
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            PdfUaInspection inspection = PdfUaTagger.inspect(doc);
            assertThat(inspection.hasStructTreeRoot()).as("/StructTreeRoot must be present").isTrue();
            assertThat(inspection.marked()).as("/MarkInfo /Marked must be true").isTrue();
            assertThat(inspection.language()).as("/Lang must match BCP-47 tag").isEqualTo(expectedLang);
            assertThat(inspection.displayDocTitle()).as("/ViewerPreferences /DisplayDocTitle must be true").isTrue();
            assertThat(inspection.readingDirection()).as("/ViewerPreferences /Direction").isEqualTo(expectedDirection);
            assertThat(inspection.hasPdfUaPart1()).as("XMP pdfuaid:part=1 must be stamped").isTrue();
            assertThat(inspection.creator()).isEqualTo("Hydrogen SIS");
            assertThat(inspection.producer()).isEqualTo("Hydrogen SIS");
            assertThat(inspection.title()).isEqualTo(expectedTitle);
            assertThat(inspection.isPdfUaCompliant()).isTrue();

            PDDocumentInformation info = doc.getDocumentInformation();
            assertThat(info.getAuthor()).isNullOrEmpty();
            String userHome = System.getProperty("user.home", "");
            if (!userHome.isBlank()) {
                assertThat(inspection.xmpXml()).doesNotContain(userHome);
                assertThat(new String(pdfBytes, StandardCharsets.ISO_8859_1)).doesNotContain(userHome);
            }
        }
    }

    private static String extractNormalizedText(byte[] pdfBytes) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            return new PDFTextStripper().getText(doc).replaceAll("\\s+", " ").strip();
        }
    }
}
