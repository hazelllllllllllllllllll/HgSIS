package org.hydrogen.web.attendance;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.attendance.CountDayAuditModels;
import org.hydrogen.domain.attendance.CountDayAuditService;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.hydrogen.web.ui.shell.UiShellFilter;
import org.hydrogen.web.ui.shell.UiShellRegistry;
import org.hydrogen.web.ui.shell.UiShellRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + live SQL Server
 * tests for Wave A Track A4 ({@code V053}/{@code V054}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep} (including {@code /state-reporting}), RBAC, CSRF, and strict no-store headers;</li>
 *   <li>Creating/refreshing a Fall Count Day audit, updating a student determination, teacher electronic attestation
 *       with SHA-256 digest, principal co-sign, downloading a {@code %PDF-} ISD Audit Binder, and locking the cycle;</li>
 *   <li>Shell navigation &amp; {@link UiShellContext} wiring for {@code /state-reporting/cepi} and
 *       {@code /attendance/count-day};</li>
 *   <li>Strict CSP, zero raw hex, zero disallowed hues, zero visible inputs inside {@code <td>}, icon verification,
 *       and copy-hygiene checks.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = CountDayAuditWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class CountDayAuditWebTest {

    private static final String HOST = "count-day-web.test";
    private static final LocalDate COUNT_DATE = LocalDate.of(2026, 10, 7);
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-count-day-web-test-key!".getBytes(StandardCharsets.UTF_8));

    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School",
            "MI" + "STAR",
            "Sky" + "ward",
            "Infinite " + "Campus",
            "Syn" + "ergy",
            "Ae" + "ries",
            "Met" + "ro",
            "Share" + "Point",
            "Off" + "ice",
            "Win" + "dows");
    private static final String DISALLOWED_HEX_A = "0072" + "78";
    private static final String DISALLOWED_HEX_B = "0775" + "68";
    private static final String DISALLOWED_HUE_TOKEN = "--ui-" + "te" + "al";
    private static final String DISALLOWED_HUE_WORD = "te" + "al";

    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern RAW_HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern TD_VISIBLE_INPUT = Pattern.compile(
            "<td[^>]*>(?:(?!</td).)*(<select\\b|<textarea\\b|<input\\b(?![^>]*type\\s*=\\s*\"hidden\"))",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ICON_REF = Pattern.compile(
            "@template\\.layout\\.icon\\(\\s*name\\s*=\\s*\"([a-z0-9_]+)\"|data-icon=\"([a-z0-9_]+)\"");

    private static final ConcurrentHashMap<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static TenantDescriptor tenant;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long sectionId;
    private static long studentOneId;
    private static long studentTwoId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpDatabase() throws Exception {
        dbName = SharedSqlServer.createDatabase("cda_web");
        dbOpsName = SharedSqlServer.createDatabase("cda_web_ops");
        tenant = new TenantDescriptor(
                "countday-a",
                "Alder Ridge Public Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(tenant), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient db = JdbcClient.create(ds);

        // Allow email-OTP sign-in for privileged test users in this web integration test (V063 defaults to 1).
        db.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();

        long districtId = insert(db,
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'countday-a', N'Alder Ridge Public Schools', N'82010')");
        schoolId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (" + districtId + ", N'Alder Ridge High School', N'04512')");
        long schoolYearId = insert(db,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(db,
                "INSERT INTO dbo.terms (school_year_id, school_id, name, code, term_kind, is_current, starts_on, ends_on) "
                        + "VALUES (" + schoolYearId + ", NULL, N'Fall 2026', N'S1', N'semester', 1, '2026-08-25', '2027-01-22')");

        seedUser(db, "admin@cda.test", "Dana Admin", "district_admin", null);
        seedUser(db, "principal@cda.test", "Sam Principal", "school_admin", schoolId);
        long teacherUserId = seedUser(db, "teacher@cda.test", "Morgan Teacher", "teacher", schoolId);
        seedUserWithoutRole(db, "staff@cda.test", "Taylor Staff");

        long bellId = insert(db,
                "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                        + schoolId + ", " + schoolYearId + ", N'Regular Bell', 1)");
        long periodId = insert(db,
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                        + "VALUES (" + bellId + ", 1, N'P1', N'Period 1', '08:00:00', '08:55:00', 55, 1, 10)");
        long courseId = insert(db,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolId + ", N'ALG2', N'Algebra II')");
        sectionId = insert(db,
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, takes_attendance, active) "
                        + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', " + periodId + ", 1, 1)");
        db.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionId, teacherUserId).update();

        studentOneId = createStudent(db, schoolId, schoolYearId, "CDA-101", "9940281901", "Maya", "Alvarez", "11");
        studentTwoId = createStudent(db, schoolId, schoolYearId, "CDA-102", "9940281902", "Noah", "Brooks", "10");

        db.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentOneId, sectionId).update();
        db.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentTwoId, sectionId).update();

        // Seed Count Day attendance marks for frozen section attestation view.
        Long presentCodeId = db.sql("SELECT TOP (1) id FROM dbo.attendance_codes WHERE code = N'P' ORDER BY id ASC")
                .query(Long.class).optional().orElse(null);
        Long absentCodeId = db.sql("SELECT TOP (1) id FROM dbo.attendance_codes WHERE code = N'A' ORDER BY id ASC")
                .query(Long.class).optional().orElse(null);
        if (presentCodeId != null) {
            db.sql("""
                            INSERT INTO dbo.attendance_records (
                                student_id, section_id, school_id, attendance_date, attendance_code_id,
                                source, recorded_by_user_id
                            )
                            VALUES (?, ?, ?, ?, ?, N'teacher', ?)
                            """)
                    .params(studentOneId, sectionId, schoolId, COUNT_DATE, presentCodeId, teacherUserId)
                    .update();
            // Prior attendance for studentTwo before Count Day so the 10-day return rule applies.
            db.sql("""
                            INSERT INTO dbo.attendance_records (
                                student_id, section_id, school_id, attendance_date, attendance_code_id,
                                source, recorded_by_user_id
                            )
                            VALUES (?, ?, ?, ?, ?, N'teacher', ?)
                            """)
                    .params(studentTwoId, sectionId, schoolId, COUNT_DATE.minusDays(7), presentCodeId, teacherUserId)
                    .update();
        }
        if (absentCodeId != null) {
            db.sql("""
                            INSERT INTO dbo.attendance_records (
                                student_id, section_id, school_id, attendance_date, attendance_code_id,
                                source, recorded_by_user_id
                            )
                            VALUES (?, ?, ?, ?, ?, N'teacher', ?)
                            """)
                    .params(studentTwoId, sectionId, schoolId, COUNT_DATE, absentCodeId, teacherUserId)
                    .update();
        }
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @Test
    @Order(1)
    void routeSweepAndStaticAssetsPassCspZeroHexHueIconAndCopyHygieneChecks() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.PROTECTED_PREFIXES)
                .contains("/state-reporting", "/attendance");

        Path cssPath = Path.of("src/main/resources/static/css/count_day_audit.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find())
                .as("count_day_audit.css must contain ZERO raw hex colors")
                .isFalse();
        assertThat(cssLower)
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HEX_B)
                .doesNotContain(DISALLOWED_HUE_TOKEN)
                .doesNotContain(DISALLOWED_HUE_WORD)
                .doesNotContain("box-shadow")
                .doesNotContain("gradient")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("count_day_audit.css", css);

        Path controllerPath = Path.of("src/main/java/org/hydrogen/web/attendance/CountDayAuditController.java");
        assertNoBannedWords("CountDayAuditController.java", Files.readString(controllerPath, StandardCharsets.UTF_8));

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        for (String name : List.of("pivots.jte", "index.jte", "attestations.jte", "my_attestations.jte")) {
            Path jtePath = Path.of("src/main/jte/attendance/count_day", name);
            String jte = Files.readString(jtePath, StandardCharsets.UTF_8);
            String lower = jte.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as(name + " zero inline style=").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as(name + " zero inline on*=").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as(name + " zero inline <script>").isFalse();
            assertThat(TD_VISIBLE_INPUT.matcher(jte).find()).as(name + " zero visible inputs in <td>").isFalse();
            assertThat(lower)
                    .as(name + " zero <svg or disallowed hues")
                    .doesNotContain("<svg")
                    .doesNotContain(DISALLOWED_HEX_A)
                    .doesNotContain(DISALLOWED_HEX_B)
                    .doesNotContain(DISALLOWED_HUE_TOKEN)
                    .doesNotContain(DISALLOWED_HUE_WORD);
            assertNoBannedWords(name, jte);

            Matcher iconMatcher = ICON_REF.matcher(jte);
            while (iconMatcher.find()) {
                String iconName = iconMatcher.group(1) != null ? iconMatcher.group(1) : iconMatcher.group(2);
                assertThat(iconsCss)
                        .as("icon '%s' referenced in %s must exist in icons.css", iconName, name)
                        .contains("[data-icon=\"" + iconName + "\"]");
            }
        }
    }

    @Test
    @Order(2)
    void shellNavigationAndModuleHrefWireCepiAndCountDayCleanly() {
        ShellNavigation.NavigationView baseline = ShellNavigation.baseline();
        for (ShellNavigation.NavArea area : baseline.areas()) {
            assertThat(area.features().stream().map(ShellNavigation.NavLink::href).toList())
                    .as(area.id() + ".features")
                    .doesNotHaveDuplicates();
            assertThat(area.reports().stream().map(ShellNavigation.NavLink::href).toList())
                    .as(area.id() + ".reports")
                    .doesNotHaveDuplicates();
        }

        ShellNavigation.NavArea stateData = baseline.areas().stream()
                .filter(a -> "state_data".equals(a.id()))
                .findFirst()
                .orElseThrow();
        assertThat(stateData.features()).extracting(ShellNavigation.NavLink::href)
                .contains("/state-reporting/cepi", "/attendance/count-day", "/attendance/count-day/my-attestations");

        ShellNavigation nav = new ShellNavigation();
        HomeReach teacherReach = new HomeReach(
                10L, false, Set.of(), false, Set.of(schoolId), ScopeFilter.NONE, Map.of(), Map.of(), Map.of());
        ShellNavigation.NavigationView teacherView = nav.forReach(teacherReach, false);
        assertThat(teacherView.allModules().stream().flatMap(m -> m.features().stream()).map(ShellNavigation.NavLink::href))
                .contains("/attendance/count-day/my-attestations")
                .doesNotContain("/attendance/count-day", "/state-reporting/cepi");

        PermissionScope all = new PermissionScope(true, Set.of());
        HomeReach cepiViewer = new HomeReach(
                11L, false, Set.of(), false, Set.of(), ScopeFilter.NONE,
                Map.of(), Map.of(), Map.of("state_reporting.cepi_view", all));
        ShellNavigation.NavigationView cepiView = nav.forReach(cepiViewer, false);
        assertThat(cepiView.canViewReports()).isTrue();
        assertThat(cepiView.allModules()).extracting(ShellNavigation.NavModule::href)
                .contains("/state-reporting/cepi");

        HomeReach countDayAuditor = new HomeReach(
                12L, false, Set.of(), false, Set.of(), ScopeFilter.NONE,
                Map.of(), Map.of(), Map.of(CountDayAuditModels.PERM_COUNT_DAY_AUDIT, all));
        ShellNavigation.NavigationView auditView = nav.forReach(countDayAuditor, false);
        assertThat(auditView.canViewReports()).isTrue();
        assertThat(auditView.allModules().stream().flatMap(m -> m.features().stream()).map(ShellNavigation.NavLink::href))
                .contains("/attendance/count-day");

        assertThat(UiShellContext.moduleHref("CEPI State Reporting")).isEqualTo("/state-reporting/cepi");
        assertThat(UiShellContext.moduleHref("State Reporting")).isEqualTo("/state-reporting/cepi");
        assertThat(UiShellContext.moduleHref("Count Day Audit")).isEqualTo("/attendance/count-day");
    }

    @Test
    @Order(3)
    void rbacCsrfAndNoStoreHeadersAreEnforced() throws Exception {
        Browser anon = new Browser();
        assertThat(anon.get("/attendance/count-day").statusCode()).isIn(302, 401);
        assertThat(anon.get("/attendance/count-day/attestations").statusCode()).isIn(302, 401);
        assertThat(anon.get("/attendance/count-day/my-attestations").statusCode()).isIn(302, 401);

        Browser teacher = signedIn("teacher@cda.test");
        HttpResponse<String> teacherDeniedIndex = teacher.get("/attendance/count-day");
        assertThat(teacherDeniedIndex.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(teacherDeniedIndex);
        assertThat(teacher.get("/attendance/count-day/attestations").statusCode()).isEqualTo(403);

        HttpResponse<String> teacherDesk = teacher.get("/attendance/count-day/my-attestations");
        assertThat(teacherDesk.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(teacherDesk);
        assertRenderedHtmlHygiene(teacherDesk.body());

        Browser staff = signedIn("staff@cda.test");
        assertThat(staff.get("/attendance/count-day").statusCode()).isEqualTo(403);
        assertThat(staff.get("/attendance/count-day/attestations").statusCode()).isEqualTo(403);

        Browser admin = signedIn("admin@cda.test");
        // Missing CSRF token rejected
        assertThat(admin.post("/attendance/count-day/audits", Map.of("cycleKind", "fall_october")).statusCode())
                .isEqualTo(403);
    }

    @Test
    @Order(4)
    void endToEndCountDayAuditAttestationCosignPdfAndLockLifecycle() throws Exception {
        JdbcClient db = JdbcClient.create(ds);

        // 1. Admin creates/refreshes Fall Count Day audit snapshot
        Browser admin = signedIn("admin@cda.test");
        HttpResponse<String> initialPage = admin.get("/attendance/count-day");
        assertThat(initialPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(initialPage);
        assertRenderedHtmlHygiene(initialPage.body());
        String adminCsrf = extractCsrf(initialPage.body());

        HttpResponse<String> created = admin.post("/attendance/count-day/audits", Map.of(
                "_csrf", adminCsrf,
                "cycleKind", "fall_october",
                "countDate", COUNT_DATE.toString()));
        assertThat(created.statusCode()).isEqualTo(303);
        String createdLocation = created.headers().firstValue("Location").orElse("");
        assertThat(createdLocation).startsWith("/attendance/count-day?auditId=").contains("notice=audit_refreshed");

        HttpResponse<String> workbench = admin.get(createdLocation);
        assertThat(workbench.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(workbench);
        assertRenderedHtmlHygiene(workbench.body());
        assertThat(workbench.body())
                .contains("Claimed FTE")
                .contains("Present on Count Day")
                .contains("Pending 10/30-Day Return")
                .contains("Teacher Attestations Signed")
                .contains("Download ISD Audit Binder PDF")
                .contains("data-no-boost")
                .contains("data-no-row-select")
                .contains("data-pii-blur")
                .contains("Alvarez")
                .contains("Brooks");

        long auditId = db.sql("SELECT TOP (1) id FROM dbo.count_day_audits ORDER BY id DESC")
                .query(Long.class).single();
        long detId = db.sql("SELECT TOP (1) id FROM dbo.count_day_student_determinations WHERE audit_id = ? AND student_id = ?")
                .params(auditId, studentTwoId)
                .query(Long.class).single();

        // 2. Admin updates a student determination
        HttpResponse<String> updatedDet = admin.post(
                "/attendance/count-day/audits/" + auditId + "/determinations/" + detId,
                Map.of(
                        "_csrf", extractCsrf(workbench.body()),
                        "claimedFte", "1.00",
                        "auditStatus", "excused_30_day_returned",
                        "returnDate", "2026-10-14",
                        "auditorNotes", "Verified return after documented medical absence",
                        "evidenceRef", "MED-2026-88"));
        assertThat(updatedDet.statusCode()).isEqualTo(303);
        assertThat(updatedDet.headers().firstValue("Location"))
                .hasValue("/attendance/count-day?auditId=" + auditId + "&notice=determination_saved");

        String savedStatus = db.sql("SELECT audit_status FROM dbo.count_day_student_determinations WHERE id = ?")
                .param(detId).query(String.class).single();
        assertThat(savedStatus).isEqualTo("excused_30_day_returned");

        HttpResponse<String> afterDet = admin.get("/attendance/count-day?auditId=" + auditId + "&notice=determination_saved");
        assertThat(afterDet.statusCode()).isEqualTo(200);
        assertThat(afterDet.body()).contains("Returned (30-Day Excused)").contains("MED-2026-88");

        // 3. Teacher electronically attests Count Day attendance for assigned section
        Browser teacher = signedIn("teacher@cda.test");
        HttpResponse<String> myAttestBefore = teacher.get("/attendance/count-day/my-attestations");
        assertThat(myAttestBefore.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(myAttestBefore);
        assertRenderedHtmlHygiene(myAttestBefore.body());
        assertThat(myAttestBefore.body())
                .contains("ALG2-01")
                .contains("Certify Count Day Attendance")
                .contains("data-pii-blur");

        HttpResponse<String> attested = teacher.post(
                "/attendance/count-day/audits/" + auditId + "/sections/" + sectionId + "/attest",
                Map.of("_csrf", extractCsrf(myAttestBefore.body())));
        assertThat(attested.statusCode()).isEqualTo(303);
        assertThat(attested.headers().firstValue("Location"))
                .hasValue("/attendance/count-day/my-attestations?notice=section_attested");

        HttpResponse<String> myAttestAfter = teacher.get("/attendance/count-day/my-attestations?notice=section_attested");
        assertThat(myAttestAfter.statusCode()).isEqualTo(200);
        assertThat(myAttestAfter.body()).contains("Verified SHA-256");

        long attestId = db.sql("SELECT TOP (1) id FROM dbo.count_day_teacher_attestations WHERE audit_id = ? AND section_id = ?")
                .params(auditId, sectionId).query(Long.class).single();
        String snapHash = db.sql("SELECT attendance_snapshot_sha256 FROM dbo.count_day_teacher_attestations WHERE id = ?")
                .param(attestId).query(String.class).single();
        assertThat(snapHash).hasSize(64);
        Integer unlockedMarks = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.attendance_records
                        WHERE section_id = ? AND attendance_date = ? AND clerk_locked = 0
                        """)
                .params(sectionId, COUNT_DATE)
                .query(Integer.class).single();
        assertThat(unlockedMarks).isZero();

        // 4. Principal views chase list & co-signs teacher attestation
        Browser principal = signedIn("principal@cda.test");
        HttpResponse<String> chaseList = principal.get("/attendance/count-day/attestations?auditId=" + auditId);
        assertThat(chaseList.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(chaseList);
        assertRenderedHtmlHygiene(chaseList.body());
        assertThat(chaseList.body())
                .contains("ALG2-01")
                .contains("Signed")
                .contains("Principal Co-Sign");

        HttpResponse<String> cosigned = principal.post(
                "/attendance/count-day/audits/" + auditId + "/attestations/" + attestId + "/cosign",
                Map.of("_csrf", extractCsrf(chaseList.body())));
        assertThat(cosigned.statusCode()).isEqualTo(303);
        assertThat(cosigned.headers().firstValue("Location"))
                .hasValue("/attendance/count-day/attestations?auditId=" + auditId + "&notice=attestation_cosigned");

        Long cosignerId = db.sql("SELECT principal_cosigned_by_user_id FROM dbo.count_day_teacher_attestations WHERE id = ?")
                .param(attestId).query(Long.class).single();
        assertThat(cosignerId).isNotNull();

        HttpResponse<String> chaseAfter = principal.get("/attendance/count-day/attestations?auditId=" + auditId);
        assertThat(chaseAfter.body()).contains("Co-Signed");

        // 5. Admin downloads %PDF- ISD Audit Binder
        HttpResponse<byte[]> pdfResp = admin.getBytes("/attendance/count-day/audits/" + auditId + "/binder.pdf");
        assertThat(pdfResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(pdfResp);
        assertThat(pdfResp.headers().firstValue("Content-Type").orElse("")).startsWith("application/pdf");
        assertThat(pdfResp.headers().firstValue("Content-Disposition").orElse(""))
                .contains("attachment")
                .contains("count-day-audit-binder.pdf");
        assertThat(pdfResp.body().length).isGreaterThan(100);
        assertThat(new String(pdfResp.body(), 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");

        // 6. Admin locks the Count Day audit cycle
        HttpResponse<String> locked = admin.post(
                "/attendance/count-day/audits/" + auditId + "/lock",
                Map.of("_csrf", extractCsrf(afterDet.body())));
        assertThat(locked.statusCode()).isEqualTo(303);
        assertThat(locked.headers().firstValue("Location"))
                .hasValue("/attendance/count-day?auditId=" + auditId + "&notice=audit_locked");

        String finalAuditStatus = db.sql("SELECT status FROM dbo.count_day_audits WHERE id = ?")
                .param(auditId).query(String.class).single();
        assertThat(finalAuditStatus).isEqualTo("locked");

        HttpResponse<String> lockedPage = admin.get("/attendance/count-day?auditId=" + auditId);
        assertThat(lockedPage.statusCode()).isEqualTo(200);
        assertThat(lockedPage.body()).contains("Audit Cycle Locked");
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary")).anyMatch(v -> v.contains("Cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertRenderedHtmlHygiene(String html) {
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("rendered HTML zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("rendered HTML zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("rendered HTML zero inline <script>").isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(html).find()).as("rendered HTML zero visible inputs inside <td>").isFalse();
        assertNoBannedWords("rendered HTML", html);
    }

    private static void assertNoBannedWords(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("%s must not contain banned word '%s'", where, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static long seedUser(JdbcClient db, String email, String name, String roleKey, Long schoolId) {
        long uid = seedUserWithoutRole(db, email, name);
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(uid, rid).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, schoolId).update();
        }
        return uid;
    }

    private static long seedUserWithoutRole(JdbcClient db, String email, String name) {
        long uid = insert(db, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + name + "', N'active')");
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email).update();
        return uid;
    }

    private static long createStudent(
            JdbcClient db, long schoolId, long yearId, String sisId, String uic, String first, String last, String grade) {
        long sid = insert(db, "INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + first + "', N'" + last + "', N'" + grade + "', N'active')");
        db.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) "
                + "VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-25', N'active')")
                .params(sid, schoolId, yearId, grade).update();
        return sid;
    }

    private static long insert(JdbcClient db, String sql) {
        return db.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signInPage = browser.get("/sign-in");
        assertThat(signInPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(signInPage.body());
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP code for %s", email).isNotBlank();
        HttpResponse<String> done = browser.post("/sign-in/email/verify", Map.of(
                "_csrf", extractCsrf(sent.body()),
                "email", email,
                "code", code));
        assertThat(done.statusCode()).isIn(302, 303);
        return browser;
    }

    private final class Browser {
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<byte[]> getBytes(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "application/pdf");
            applyCookies(req);
            HttpResponse<byte[]> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (var entry : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0].trim();
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || setCookie.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        CountDayAuditService.class,
        CountDayAuditController.class,
        AppLockService.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenant.hostnames().contains(normalizedHost) ? Optional.of(tenant) : Optional.empty();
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
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (districtSlug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
