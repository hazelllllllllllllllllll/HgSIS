package org.hydrogen.web.reportcards;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.grading.gradebook.GradebookDomainConfig;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.reportcards.ReportCardDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.standards.StandardsDomainConfig;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.hydrogen.web.standards.StandardsController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Live SQL Server HTTP integration test for Phase 2 Report Cards &amp; Family Standards:
 * Phase 1 {@code reportcards/index.jte} UI polish, bulk batch PDF packets, Bengali &amp; Arabic RTL browser print
 * queues, double-gated Portal Released Report Cards + read receipts, Family Standards Mastery flat segmented SVG
 * bars, FERPA Age-18 403 enforcement, zero inline styles, zero banned words, and FERPA access logging.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = StandardsPhase2ControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true"
        })
class StandardsPhase2ControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;

    private static long schoolA;
    private static long yearId;
    private static long periodId;
    private static long courseId;
    private static long sectionId;
    private static long hsSectionId;

    private static long districtAdmin;
    private static long schoolAdmin;
    private static long teacherA;
    private static long guardianEsUser;
    private static long guardianEsId;
    private static long guardianAdultUser;
    private static long adultStudentUser;

    private static long studentEn;
    private static long studentEs;
    private static long studentAr;
    private static long studentBn;
    private static long adultStudent;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("sbg_p2_web");
        tenant = new TenantDescriptor(
                "sbg-p2w", "Willow Creek District", Set.of("sbg-p2w.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(6);

        JdbcClient jdbc = JdbcClient.create(ds);
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'sbg-p2w', N'Willow Creek District')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Birch Elementary', N'04511')", "schools");
        yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");
        long termId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearId + ", N'Full Year', '2026-08-25', '2027-06-11')", "terms");
        periodId = insert(jdbc, "INSERT INTO dbo.grading_periods (school_id, school_year_id, term_id, code, name, starts_on, ends_on, status) "
                + "VALUES (" + schoolA + ", " + yearId + ", " + termId + ", N'T1', N'Trimester 1', '2026-08-25', '2026-11-20', N'open')", "grading_periods");

        districtAdmin = userWithRole(jdbc, "dadmin@p2w.test", "district_admin", null);
        schoolAdmin = userWithRole(jdbc, "sadmin@p2w.test", "school_admin", schoolA);
        teacherA = userWithRole(jdbc, "teacher@p2w.test", "teacher", schoolA);

        courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'ELA-3', N'Grade 3 ELA', 0.00)", "courses");
        long hsCourseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'HIST12', N'US History 12', 1.00)", "courses");
        sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, is_homeroom) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseId + ", N'01', 1)", "sections");
        hsSectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + hsCourseId + ", N'01')", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherA).update();

        LocalDate minorDob = LocalDate.now(ZoneOffset.UTC).minusYears(8);
        studentEn = student(jdbc, "P2W-EN", "Clara", "Brooks", "3", minorDob.toString());
        studentEs = student(jdbc, "P2W-ES", "Sofia", "Delgado", "3", minorDob.toString());
        studentAr = student(jdbc, "P2W-AR", "Nadia", "Khoury", "3", minorDob.toString());
        studentBn = student(jdbc, "P2W-BN", "Rohan", "Das", "3", minorDob.toString());
        adultStudent = student(jdbc, "P2W-18", "Devon", "Parker", "12", "2000-01-15");

        for (long sid : List.of(studentEn, studentEs, studentAr, studentBn)) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, sectionId).update();
        }
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(adultStudent, hsSectionId).update();

        guardianEsUser = plainUser(jdbc, "parent.es@p2w.test", "Elena Delgado");
        guardianEsId = guardianWithUser(jdbc, studentEs, guardianEsUser, "Elena", "Delgado", "Spanish");
        guardian(jdbc, studentAr, "Tariq", "Khoury", "Arabic");
        guardian(jdbc, studentBn, "Priya", "Das", "Bengali");

        guardianAdultUser = plainUser(jdbc, "parent.18@p2w.test", "Morgan Parker");
        guardianWithUser(jdbc, adultStudent, guardianAdultUser, "Morgan", "Parker", "English");

        adultStudentUser = plainUser(jdbc, "devon.parker@p2w.test", "Devon Parker");
        jdbc.sql("UPDATE dbo.students SET custom_fields_json = ? WHERE id = ?")
                .params("{\"portalUserId\":" + adultStudentUser + "}", adultStudent).update();

        jdbc.sql("INSERT INTO dbo.term_marks (student_id, section_id, grading_period_id, school_year_id, school_id, "
                + "percentage, letter_grade, credits_attempted, credits_earned, status) "
                + "VALUES (?, ?, ?, ?, ?, 91.500, N'A-', 1.00, 1.00, N'posted')")
                .params(adultStudent, hsSectionId, periodId, yearId, schoolA).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void bulkPrintPortalReportCardsAndFamilyStandardsMeetUiSecurityAndCspContracts() throws Exception {
        JdbcClient jdbc = JdbcClient.create(ds);

        // Import catalog, map Grade 3 ELA, enter and post marks for K-5 students.
        assertThat(post(districtAdmin, "/district/standards/import-pack", "schoolYearId=" + yearId).statusCode())
                .isEqualTo(302);
        long g3DomainId = jdbc.sql("""
                        SELECT TOP 1 d.id FROM dbo.standards_domains d
                        JOIN dbo.standards_frameworks f ON f.id = d.framework_id
                        WHERE f.grade_level = N'3' ORDER BY d.sort_order
                        """).query(Long.class).single();
        assertThat(post(districtAdmin, "/district/standards/mappings",
                "courseId=" + courseId + "&domainId=" + g3DomainId + "&gradeLevel=3").statusCode())
                .isEqualTo(302);

        List<Long> stdIds = jdbc.sql("SELECT id FROM dbo.reporting_standards WHERE domain_id = ? ORDER BY sort_order")
                .param(g3DomainId).query(Long.class).list();
        long std1 = stdIds.get(0);
        long std2 = stdIds.get(1);

        String marksForm = "periodId=" + periodId + "&domainId=" + g3DomainId
                + "&m_" + studentEn + "_" + std1 + "=4"
                + "&m_" + studentEs + "_" + std1 + "=4"
                + "&m_" + studentEs + "_" + std2 + "=3&a_" + studentEs + "_" + std2 + "=1"
                + "&m_" + studentAr + "_" + std1 + "=3"
                + "&m_" + studentBn + "_" + std1 + "=2";
        assertThat(post(teacherA, "/standards/sections/" + sectionId + "/marks", marksForm).statusCode()).isEqualTo(302);
        assertThat(post(teacherA, "/standards/sections/" + sectionId + "/post",
                "periodId=" + periodId + "&domainId=" + g3DomainId).statusCode()).isEqualTo(302);

        // Add one published check and one unpublished check directly for Sofia (studentEs).
        long pubEvId = insert(jdbc, "INSERT INTO dbo.standards_evidence_items (section_id, grading_period_id, title, evidence_date, notes, published_to_portal) "
                + "VALUES (" + sectionId + ", " + periodId + ", N'Published reading check', '2026-10-08', N'Clear summary', 1)", "standards_evidence_items");
        jdbc.sql("INSERT INTO dbo.standards_evidence_scores (evidence_item_id, reporting_standard_id, student_id, proficiency_code, numeric_rank, status_code) "
                + "VALUES (?, ?, ?, N'4', 4.00, N'scored')").params(pubEvId, std1, studentEs).update();
        long privEvId = insert(jdbc, "INSERT INTO dbo.standards_evidence_items (section_id, grading_period_id, title, evidence_date, notes, published_to_portal) "
                + "VALUES (" + sectionId + ", " + periodId + ", N'Unpublished draft check', '2026-10-09', N'Internal only', 0)", "standards_evidence_items");
        jdbc.sql("INSERT INTO dbo.standards_evidence_scores (evidence_item_id, reporting_standard_id, student_id, proficiency_code, numeric_rank, status_code) "
                + "VALUES (?, ?, ?, N'2', 2.00, N'scored')").params(privEvId, std1, studentEs).update();

        // Publish run held initially.
        assertThat(post(schoolAdmin, "/report-cards/publish",
                "schoolId=" + schoolA + "&periodId=" + periodId + "&runLabel=T1+Report+Card&release=hold").statusCode())
                .isEqualTo(302);
        long runId = jdbc.sql("SELECT TOP 1 id FROM dbo.report_card_runs WHERE school_id = ? ORDER BY id DESC")
                .param(schoolA).query(Long.class).single();

        // 1. Verify Phase 1 reportcards/index.jte cleanup items.
        HttpResponse<String> deskPage = get(schoolAdmin, "/report-cards?schoolId=" + schoolA + "&periodId=" + periodId + "&runId=" + runId);
        assertThat(deskPage.statusCode()).isEqualTo(200);
        String deskHtml = deskPage.body();
        assertThat(deskHtml).contains("bulk print").contains("sbg-row-disclosure");
        assertThat(deskHtml).doesNotContain("app-button--raised").doesNotContain("app-button--outlined")
                .doesNotContain("std-kpi--teal").doesNotContain("#007278");
        assertNoInputInsideTd(deskHtml);
        assertCleanHtml(deskHtml, "Sofia", "Delgado");

        // 2. Bulk print desk & packet generation.
        assertThat(get(teacherA, "/report-cards/bulk-print").statusCode()).isEqualTo(403);
        HttpResponse<String> bulkPage = get(schoolAdmin, "/report-cards/bulk-print?schoolId=" + schoolA + "&runId=" + runId);
        assertThat(bulkPage.statusCode()).isEqualTo(200);
        assertThat(bulkPage.body()).contains("<progress class=\"sbg-progress\"").contains("Bengali queue (bn)");
        assertCleanHtml(bulkPage.body(), "Sofia", "Delgado");

        assertThat(post(schoolAdmin, "/report-cards/bulk-print",
                "schoolId=" + schoolA + "&runId=" + runId + "&sortOrder=homeroom&languageFilter=all&recipientScope=all"
                        + "&outputFormat=merged_duplex_pdf&duplexPad=true&includeCoverSheets=true").statusCode())
                .isEqualTo(302);

        HttpResponse<byte[]> enPacket = getBytes(schoolAdmin, "/report-cards/bulk-print/" + runId + "/packet/en.pdf");
        assertThat(enPacket.statusCode()).isEqualTo(200);
        assertThat(enPacket.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(new String(enPacket.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        HttpResponse<byte[]> esPacket = getBytes(schoolAdmin, "/report-cards/bulk-print/" + runId + "/packet/es.pdf");
        assertThat(esPacket.statusCode()).isEqualTo(200);
        assertThat(new String(esPacket.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Bengali packet URL redirects 303 to UTF-8 browser print batch queue.
        HttpResponse<String> bnRedirect = get(schoolAdmin, "/report-cards/bulk-print/" + runId + "/packet/bn.pdf");
        assertThat(bnRedirect.statusCode()).isEqualTo(303);
        assertThat(bnRedirect.headers().firstValue("Location")).contains("/report-cards/bulk-print/" + runId + "/print/bn");

        HttpResponse<String> bnBatch = get(schoolAdmin, "/report-cards/bulk-print/" + runId + "/print/bn");
        assertThat(bnBatch.statusCode()).isEqualTo(200);
        assertThat(bnBatch.body()).contains("\u09b0\u09bf\u09aa\u09cb\u09b0\u09cd\u099f \u0995\u09be\u09b0\u09cd\u09a1")
                .contains("sbg-batch-sheet").contains("sbg-blank-pad");
        assertCleanHtml(bnBatch.body(), "Rohan", "Das");

        HttpResponse<String> arBatch = get(schoolAdmin, "/report-cards/bulk-print/" + runId + "/print/ar");
        assertThat(arBatch.statusCode()).isEqualTo(200);
        assertThat(arBatch.body()).contains("dir=\"rtl\"").contains("\u0628\u0637\u0627\u0642\u0629 \u0627\u0644\u062a\u0642\u0631\u064a\u0631");
        assertCleanHtml(arBatch.body(), "Nadia", "Khoury");

        // 3. Portal double-gate: future portal_release_at is hidden, released is visible + records read receipt.
        long esSnapId = snapshotId(jdbc, studentEs);
        long adultSnapId = snapshotId(jdbc, adultStudent);

        LocalDateTime futureRelease = LocalDateTime.now(ZoneOffset.UTC).plusDays(5);
        jdbc.sql("UPDATE dbo.report_card_runs SET portal_release_at = ? WHERE id = ?")
                .params(futureRelease, runId).update();
        HttpResponse<String> futurePortal = get(guardianEsUser, "/portal/students/" + studentEs + "/report-cards");
        assertThat(futurePortal.statusCode()).isEqualTo(200);
        assertThat(futurePortal.body()).contains("No report cards have been released");
        assertThat(get(guardianEsUser, "/portal/students/" + studentEs + "/report-cards/" + esSnapId + ".pdf").statusCode())
                .isEqualTo(404);

        // Release run now -> guardian downloads Spanish PDF & receipt is recorded.
        LocalDateTime pastRelease = LocalDateTime.now(ZoneOffset.UTC).minusHours(1);
        jdbc.sql("UPDATE dbo.report_card_runs SET portal_release_at = ? WHERE id = ?")
                .params(pastRelease, runId).update();

        HttpResponse<String> portalRcPage = get(guardianEsUser, "/portal/students/" + studentEs + "/report-cards");
        assertThat(portalRcPage.statusCode()).isEqualTo(200);
        assertThat(portalRcPage.body()).contains("T1 Report Card").contains("Standards report card");
        assertCleanHtml(portalRcPage.body(), "Sofia", "Delgado");

        HttpResponse<byte[]> portalPdf = getBytes(guardianEsUser, "/portal/students/" + studentEs + "/report-cards/" + esSnapId + ".pdf");
        assertThat(portalPdf.statusCode()).isEqualTo(200);
        assertThat(new String(portalPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(jdbc.sql("SELECT view_count FROM dbo.report_card_view_receipts WHERE snapshot_id = ? AND guardian_id = ?")
                .params(esSnapId, guardianEsId).query(Integer.class).single()).isEqualTo(1);

        HttpResponse<String> portalPrintAr = get(guardianEsUser, "/portal/students/" + studentEs + "/report-cards/" + esSnapId + "/print?lang=ar");
        assertThat(portalPrintAr.statusCode()).isEqualTo(200);
        assertThat(portalPrintAr.body()).contains("dir=\"rtl\"").contains("Back to report cards");
        assertCleanHtml(portalPrintAr.body(), "Sofia", "Delgado");

        // 4. FERPA Age-18 403 for unwaived guardian, 200 for adult student self.
        assertThat(get(guardianAdultUser, "/portal/students/" + adultStudent + "/report-cards").statusCode()).isEqualTo(403);
        assertThat(get(guardianAdultUser, "/portal/students/" + adultStudent + "/report-cards/" + adultSnapId + ".pdf").statusCode()).isEqualTo(403);
        assertThat(get(guardianAdultUser, "/portal/students/" + adultStudent + "/standards").statusCode()).isEqualTo(403);

        HttpResponse<String> adultSelfPage = get(adultStudentUser, "/portal/students/" + adultStudent + "/report-cards");
        assertThat(adultSelfPage.statusCode()).isEqualTo(200);
        assertCleanHtml(adultSelfPage.body(), "Devon", "Parker");
        HttpResponse<byte[]> adultSelfPdf = getBytes(adultStudentUser, "/portal/students/" + adultStudent + "/report-cards/" + adultSnapId + ".pdf");
        assertThat(adultSelfPdf.statusCode()).isEqualTo(200);
        assertThat(new String(adultSelfPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 5. Family Standards Mastery Progress Summary with flat segmented SVG bar & accessible table.
        HttpResponse<String> portalStdPage = get(guardianEsUser, "/portal/students/" + studentEs + "/standards");
        assertThat(portalStdPage.statusCode()).isEqualTo(200);
        String stdHtml = portalStdPage.body();
        assertThat(stdHtml).contains("<svg class=\"sbg-bar-svg\" viewBox=\"0 0 200 10\"")
                .contains("class=\"sbg-seg--4\"")
                .contains("class=\"sbg-seg--3\"")
                .contains("class=\"b3c-table-wide sbg-stack\"")
                .contains("Published reading check")
                .doesNotContain("Unpublished draft check")
                .doesNotContain("#007278");
        assertCleanHtml(stdHtml, "Sofia", "Delgado");

        // 6. FERPA access log captures Phase 2 actions.
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("""
                            SELECT COUNT(*) FROM dbo.access_log_entries
                            WHERE action IN (
                                N'viewed_report_card_bulk_print',
                                N'generated_bulk_report_cards_pdf',
                                N'downloaded_bulk_report_cards_pdf',
                                N'viewed_portal_report_cards',
                                N'downloaded_portal_report_card_pdf',
                                N'viewed_portal_standards_progress')
                            """).query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(6);
        });
    }

    private static void assertCleanHtml(String html, String first, String last) {
        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(titleMatcher.find()).isTrue();
        String title = titleMatcher.group(1);
        assertThat(title).doesNotContain(first).doesNotContain(last);
        assertThat(html).as("Zero inline style attributes allowed under strict CSP")
                .doesNotContainPattern("(?i)\\sstyle\\s*=\\s*\"");
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("Rendered HTML must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static void assertNoInputInsideTd(String html) {
        Matcher tdMatcher = Pattern.compile("<td\\b[^>]*>(.*?)</td>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE).matcher(html);
        while (tdMatcher.find()) {
            String cell = tdMatcher.group(1).toLowerCase(Locale.ROOT);
            assertThat(cell).as("No <input> or <select> allowed inside <td>").doesNotContain("<input").doesNotContain("<select");
        }
    }

    private HttpResponse<String> get(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sbg-p2w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sbg-p2w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> post(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sbg-p2w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static long snapshotId(JdbcClient jdbc, long studentId) {
        return jdbc.sql("SELECT TOP 1 id FROM dbo.report_card_snapshots WHERE student_id = ? AND superseded_by_snapshot_id IS NULL ORDER BY id DESC")
                .param(studentId).query(Long.class).single();
    }

    private static long plainUser(JdbcClient jdbc, String email, String displayName) {
        return insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')", "users");
    }

    private static long userWithRole(JdbcClient jdbc, String email, String roleKey, Long schoolId) {
        long uid = plainUser(jdbc, email, email);
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long student(JdbcClient jdbc, String sisId, String first, String last, String grade, String dob) {
        long id = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'" + sisId + "', N'99801" + sisId.replace("-", "") + "', N'99801" + sisId.replace("-", "")
                + "', N'" + first + "', N'" + last + "', '" + dob + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, ?, '2026-08-25', 1)")
                .params(id, schoolA, yearId, grade).update();
        return id;
    }

    private static long guardianWithUser(JdbcClient jdbc, long studentId, long userId, String first, String last, String lang) {
        long g = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, preferred_language) VALUES ("
                + userId + ", N'" + first + "', N'" + last + "', N'" + lang + "')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, educational_rights, emergency_priority) VALUES (?, ?, 1, 1)")
                .params(studentId, g).update();
        return g;
    }

    private static void guardian(JdbcClient jdbc, long studentId, String first, String last, String lang) {
        long g = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, preferred_language) VALUES (N'"
                + first + "', N'" + last + "', N'" + lang + "')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, educational_rights, emergency_priority) VALUES (?, ?, 1, 1)")
                .params(studentId, g).update();
    }

    private static long insert(JdbcClient jdbc, String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration"
    })
    @Import({
        EnrollmentDomainConfig.class,
        GradebookDomainConfig.class,
        PortalsDomainConfig.class,
        StandardsDomainConfig.class,
        ReportCardDomainConfig.class,
        StandardsController.class,
        ReportCardController.class,
        StandardsPhase2Controller.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "sbg-p2w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "sbg-p2w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
                @Override public List<TenantDescriptor> listActive() { return List.of(tenant); }
            };
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(10, 4);
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(ds);
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }

        @Bean
        OncePerRequestFilter testActorFilter() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(
                        HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                        throws ServletException, IOException {
                    String hdr = req.getHeader("X-Test-User");
                    if (hdr != null && !hdr.isBlank()) {
                        long uid = Long.parseLong(hdr.trim());
                        req.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, uid);
                        var ctx = SecurityContextHolder.createEmptyContext();
                        ctx.setAuthentication(new HydrogenAuthentication(new AuthUser(
                                uid, "sbg-p2w", "u" + uid + "@p2w.test", "User " + uid,
                                AuthMethod.EMAIL_OTP, true, Instant.now())));
                        SecurityContextHolder.setContext(ctx);
                    }
                    try {
                        chain.doFilter(req, res);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                }
            };
        }
    }
}
