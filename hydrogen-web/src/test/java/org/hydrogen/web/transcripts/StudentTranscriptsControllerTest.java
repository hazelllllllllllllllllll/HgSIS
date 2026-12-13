package org.hydrogen.web.transcripts;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.grading.transcript.TranscriptDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring MVC + JTE + SQL Server tests for Transcript web routes:
 * <ul>
 *   <li>{@code GET /students/{id}/transcript} (GPA, 8-area MMC, entries, amendments, Privacy Blur, no-store);</li>
 *   <li>{@code POST /students/{id}/transcript/entries/{entryId}/amend} (append-only amendment + 422 on blank reason);</li>
 *   <li>{@code GET /students/{id}/transcript/pdf} &amp; {@code GET /students/{id}/report-card/pdf} (real %PDF- bytes + Unicode name);</li>
 *   <li>{@code GET/POST /transcripts/posting} (registrar posting + controlled unlock);</li>
 *   <li>Strict home-school FERPA boundary: host-school ({@code center_program}) &amp; cross-school staff receive {@code 403};</li>
 *   <li>FERPA {@code @AuditsStudentAccess} route sweep + copy hygiene (zero banned words).</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = StudentTranscriptsControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off"})
class StudentTranscriptsControllerTest {

    private static final String HOST = "district-tx.test";
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;

    private static long schoolHome;
    private static long schoolOther;
    private static long schoolHostCenter;
    private static long schoolYearId;
    private static long gradingPeriodId;

    private static long homeRegistrar;
    private static long homeSpedDirector;
    private static long homeTeacher;
    private static long hostRegistrar;
    private static long otherRegistrar;

    private static long studentUnicodeId;
    private static long termMarkCalcId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("tx_web");
        new HydrogenMigrator().migrateAllDistricts(List.of(district()), 1);
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'district-tx', N'Huron Valley Schools')");
        schoolHome = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + distId + ", N'Northview High', N'01111')");
        schoolOther = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + distId + ", N'Southview High', N'02222')");
        schoolHostCenter = insert("INSERT INTO dbo.schools (district_id, name, entity_type, state_school_code) "
                + "VALUES (" + distId + ", N'Career Tech Center', N'unique_education_provider', N'09999')");

        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, school_id, name, code, starts_on, ends_on, is_current) "
                + "VALUES (" + schoolYearId + ", NULL, N'Semester 1', N'S1', '2026-08-25', '2027-01-22', 1)");
        gradingPeriodId = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYearId + ", " + schoolHome + ", " + termId + ", N'S1', N'Semester 1', '2026-08-25', '2027-01-22')");

        homeRegistrar = createUserWithRole("reg.home@tx.test", "Home Registrar", "registrar", schoolHome);
        homeSpedDirector = createUserWithRole("sped.home@tx.test", "SpEd Director", "sped_director", schoolHome);
        homeTeacher = createUserWithRole("teach.home@tx.test", "Home Teacher", "teacher", schoolHome);
        hostRegistrar = createUserWithRole("reg.host@tx.test", "Host Center Registrar", "registrar", schoolHostCenter);
        otherRegistrar = createUserWithRole("reg.other@tx.test", "Other Registrar", "registrar", schoolOther);

        // Student with Unicode legal name, primary enrollment at schoolHome + non-primary center_program at schoolHostCenter.
        studentUnicodeId = insert("INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, birth_date, grade_level, graduation_cohort_year, status) "
                + "VALUES (" + schoolHome + ", N'NV-2042', N'9944556677', N'José María', N'Núñez-Škoda', '2010-05-10', N'11', 2028, N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, fte, enrollment_role, is_primary) VALUES "
                        + "(?, ?, ?, N'11', '2026-08-25', 0.50, N'home', 1), "
                        + "(?, ?, ?, N'11', '2026-08-25', 0.50, N'center_program', 0)")
                .params(studentUnicodeId, schoolHome, schoolYearId, studentUnicodeId, schoolHostCenter, schoolYearId)
                .update();

        long cCalc = jdbc.sql("""
                INSERT INTO dbo.courses (district_id, school_id, course_code, title, sced_code, credits, gpa_weight_tier, mmc_requirement_area, high_school_credit)
                VALUES (?, ?, N'MTH301', N'AP Calculus AB', N'02124', 0.50, N'advanced_placement', N'math', 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(distId, schoolHome).query(Long.class).single();
        long sCalc = jdbc.sql("""
                INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active)
                VALUES (?, ?, ?, ?, N'01', 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(schoolYearId, termId, schoolHome, cCalc).query(Long.class).single();

        termMarkCalcId = jdbc.sql("""
                INSERT INTO dbo.term_marks
                    (student_id, section_id, grading_period_id, school_year_id, school_id,
                     percentage, letter_grade, credits_attempted, credits_earned, status, comment)
                VALUES (?, ?, ?, ?, ?, 95.000, N'A', 0.50, 0.00, N'approved', N'Outstanding work');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(studentUnicodeId, sCalc, gradingPeriodId, schoolYearId, schoolHome).query(Long.class).single();
    }

    @AfterAll
    static void dropDatabase() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void everyTranscriptRoutePassesAccessLogSweepAndCopyHygiene() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        for (String rel : List.of("src/main/jte/transcripts/student_tab.jte", "src/main/jte/transcripts/posting.jte")) {
            String content = Files.readString(Path.of(rel));
            assertNoBannedWords(rel, content);
            assertThat(content).as(rel + " uses icon font, never inline svg").doesNotContain("<svg");
        }
    }

    @Test
    void postingAmendmentPdfAndStrictCrossCampusAuthorizationWorkEndToEnd() throws Exception {
        // 1. Registrar opens /transcripts/posting and posts term marks.
        HttpResponse<String> postingPage = getHtml(homeRegistrar, "/transcripts/posting?schoolId=" + schoolHome, null);
        assertThat(postingPage.statusCode()).isEqualTo(200);
        assertThat(postingPage.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(postingPage.headers().firstValue("Vary")).hasValue("Cookie");
        assertThat(postingPage.body()).contains("MTH301").contains("Núñez-Škoda");
        assertNoBannedWords("GET /transcripts/posting", postingPage.body());

        HttpResponse<String> postResp = postForm(
                homeRegistrar,
                "/transcripts/posting",
                "action=post&schoolId=" + schoolHome + "&gradingPeriodId=" + gradingPeriodId);
        assertThat(postResp.statusCode()).isEqualTo(303);

        // 2. Registrar opens /students/{id}/transcript -> sees GPA, 8-area MMC, entry, PDF links, Privacy Blur.
        HttpResponse<String> tabResp = getHtml(
                homeRegistrar, "/students/" + studentUnicodeId + "/transcript", "hydrogen_privacy_blur=1");
        assertThat(tabResp.statusCode()).isEqualTo(200);
        assertThat(tabResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(tabResp.headers().firstValue("Vary")).hasValue("Cookie");
        String html = tabResp.body();
        assertThat(html).contains("is-privacy-blurred").contains("data-pii-blur");
        assertThat(html).contains("Núñez-Škoda").contains("4.000").contains("5.000");
        assertThat(html).contains("Mathematics").contains("English Language Arts").contains("Electives");
        assertThat(html).contains("/students/" + studentUnicodeId + "/transcript/pdf?official=true");
        assertThat(html).contains("/students/" + studentUnicodeId + "/transcript/pdf?official=false");
        assertThat(html).contains("/students/" + studentUnicodeId + "/report-card/pdf");
        assertNoBannedWords("GET /students/{id}/transcript", html);

        // 3. Blank amendment reason returns 422.
        long entryId = jdbc.sql("SELECT id FROM dbo.transcript_entries WHERE term_mark_id = ?")
                .param(termMarkCalcId).query(Long.class).single();
        HttpResponse<String> blankAmend = postForm(
                homeRegistrar,
                "/students/" + studentUnicodeId + "/transcript/entries/" + entryId + "/amend",
                "letterGrade=A-&percentage=91.000&reason=%20%20");
        assertThat(blankAmend.statusCode()).isEqualTo(422);
        assertThat(blankAmend.body()).contains("reason is required");

        // 4. Valid amendment succeeds (303), appends immutable ledger row, updates GPA on tab.
        HttpResponse<String> okAmend = postForm(
                homeRegistrar,
                "/students/" + studentUnicodeId + "/transcript/entries/" + entryId + "/amend",
                "letterGrade=A-&percentage=91.500&reason=" + encode("Final exam rubric audit"));
        assertThat(okAmend.statusCode()).isEqualTo(303);

        HttpResponse<String> afterAmend = getHtml(homeRegistrar, "/students/" + studentUnicodeId + "/transcript", null);
        assertThat(afterAmend.statusCode()).isEqualTo(200);
        assertThat(afterAmend.body()).contains("3.700").contains("4.700").contains("Final exam rubric audit");

        // 5. Real PDF streaming for Official Transcript, Unofficial Transcript, and Term Report Card.
        HttpResponse<byte[]> officialPdf = getBytes(
                homeRegistrar, "/students/" + studentUnicodeId + "/transcript/pdf?official=true");
        assertThat(officialPdf.statusCode()).isEqualTo(200);
        assertThat(officialPdf.headers().firstValue("Content-Type")).hasValue("application/pdf");
        assertThat(officialPdf.headers().firstValue("Content-Disposition"))
                .hasValue("inline; filename=\"transcript-NV-2042.pdf\"");
        assertThat(officialPdf.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(officialPdf.headers().firstValue("Vary")).hasValue("Cookie");
        assertThat(new String(officialPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        HttpResponse<byte[]> unofficialPdf = getBytes(
                homeSpedDirector, "/students/" + studentUnicodeId + "/transcript/pdf?official=false");
        assertThat(unofficialPdf.statusCode()).isEqualTo(200);
        assertThat(new String(unofficialPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // View-only role (sped_director) gets 403 when requesting official=true PDF or posting an amendment!
        assertThat(getBytes(homeSpedDirector, "/students/" + studentUnicodeId + "/transcript/pdf?official=true").statusCode())
                .isEqualTo(403);
        assertThat(postForm(homeSpedDirector,
                "/students/" + studentUnicodeId + "/transcript/entries/" + entryId + "/amend",
                "letterGrade=B&reason=Denied").statusCode())
                .isEqualTo(403);

        HttpResponse<byte[]> reportCardPdf = getBytes(
                homeRegistrar, "/students/" + studentUnicodeId + "/report-card/pdf?gradingPeriodId=" + gradingPeriodId);
        assertThat(reportCardPdf.statusCode()).isEqualTo(200);
        assertThat(reportCardPdf.headers().firstValue("Content-Type")).hasValue("application/pdf");
        assertThat(reportCardPdf.headers().firstValue("Content-Disposition"))
                .hasValue("inline; filename=\"report-card-NV-2042.pdf\"");
        assertThat(reportCardPdf.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(new String(reportCardPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 6. Strict cross-campus / host-school (center_program) & cross-school 403 enforcement!
        for (long unauthorized : List.of(hostRegistrar, otherRegistrar, homeTeacher)) {
            assertThat(getHtml(unauthorized, "/students/" + studentUnicodeId + "/transcript", null).statusCode())
                    .as("transcript tab for user " + unauthorized).isEqualTo(403);
            assertThat(getBytes(unauthorized, "/students/" + studentUnicodeId + "/transcript/pdf").statusCode())
                    .as("transcript pdf for user " + unauthorized).isEqualTo(403);
            assertThat(getBytes(unauthorized, "/students/" + studentUnicodeId + "/report-card/pdf").statusCode())
                    .as("report card pdf for user " + unauthorized).isEqualTo(403);
            assertThat(postForm(unauthorized,
                    "/students/" + studentUnicodeId + "/transcript/entries/" + entryId + "/amend",
                    "letterGrade=B&reason=Unauthorized").statusCode())
                    .as("amend entry for user " + unauthorized).isEqualTo(403);
        }

        // Cross-school posting is also 403.
        assertThat(postForm(otherRegistrar, "/transcripts/posting",
                "action=post&schoolId=" + schoolHome + "&gradingPeriodId=" + gradingPeriodId).statusCode())
                .isEqualTo(403);

        // 7. Controlled unlock via POST /transcripts/posting (blank reason -> 422, valid reason -> 303).
        assertThat(postForm(homeRegistrar, "/transcripts/posting",
                "action=unlock&schoolId=" + schoolHome + "&gradingPeriodId=" + gradingPeriodId
                        + "&termMarkId=" + termMarkCalcId + "&reason=").statusCode())
                .isEqualTo(422);
        assertThat(postForm(homeRegistrar, "/transcripts/posting",
                "action=unlock&schoolId=" + schoolHome + "&gradingPeriodId=" + gradingPeriodId
                        + "&termMarkId=" + termMarkCalcId + "&reason=" + encode("Late retake grade")).statusCode())
                .isEqualTo(303);
        assertThat(jdbc.sql("SELECT status FROM dbo.term_marks WHERE id = ?").param(termMarkCalcId).query(String.class).single())
                .isEqualTo("draft");

        // 8. FERPA access log entries were recorded asynchronously.
        Awaitility.await().atMost(Duration.ofSeconds(15))
                .until(() -> !accessRows("/students/" + studentUnicodeId + "/transcript").isEmpty());
        assertThat(accessRows("/students/" + studentUnicodeId + "/transcript"))
                .anyMatch(r -> r.equals("viewed_student_transcript|200"));
        assertThat(accessRows("/students/" + studentUnicodeId + "/transcript/pdf"))
                .anyMatch(r -> r.equals("downloaded_transcript_pdf|200"));
    }

    // ---- Helpers ------------------------------------------------------------------------------------

    private HttpResponse<String> getHtml(long actorId, String path, String cookie) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User-Id", Long.toString(actorId))
                .header("Accept", "text/html");
        if (cookie != null) {
            req.header("Cookie", cookie);
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorId, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User-Id", Long.toString(actorId))
                .build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postForm(long actorId, String path, String formBody) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User-Id", Long.toString(actorId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> accessRows(String path) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
             var ps = c.prepareStatement("SELECT action, http_status FROM dbo.access_log_entries WHERE path = ?")) {
            ps.setString(1, path);
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1) + "|" + rs.getInt(2));
                }
            }
            return rows;
        }
    }

    private static void assertNoBannedWords(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        List<String> hits = BANNED_WORDS.stream()
                .filter(w -> lower.contains(w.toLowerCase(Locale.ROOT)))
                .toList();
        assertThat(hits).as("banned words in " + where).isEmpty();
    }

    private static String encode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    private static long createUserWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + displayName + "')");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                        + "SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(userId, schoolId, roleKey).update();
        return userId;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "district-tx", "Huron Valley Schools", Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
            "org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientAutoConfiguration",
            "org.springframework.boot.security.oauth2.client.autoconfigure.servlet.OAuth2ClientWebSecurityAutoConfiguration"
    })
    @Import({
            EnrollmentDomainConfig.class,
            TranscriptDomainConfig.class,
            StudentScopeService.class,
            AccessLogWebConfig.class,
            AccessLogRepository.class,
            PrivacyBlurController.class,
            PrivacyBlurFilter.class,
            TranscriptWeb.class,
            StudentTranscriptsController.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            TenantDescriptor tenant = district();
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return HOST.equals(normalizedHost) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenant.slug().equals(slug) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(tenant);
                }
            };
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE + 20)
        OncePerRequestFilter testActorHeaderFilter() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(
                        HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
                        throws ServletException, IOException {
                    String header = request.getHeader("X-Test-User-Id");
                    if (header != null && !header.isBlank()) {
                        request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, Long.valueOf(header.trim()));
                    }
                    filterChain.doFilter(request, response);
                }
            };
        }
    }
}
