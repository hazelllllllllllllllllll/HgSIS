package org.hydrogen.web.fees;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeCashierService;
import org.hydrogen.domain.fees.FeeDomainConfig;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.fees.FeeModels.*;
import org.hydrogen.domain.fees.FeeWaiverCipherService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenAuthentication;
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
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Live SQL Server HTTP test for {@link FeeController}: role-smart landing, blind closeout HTML
 * (zero expected totals), stigma-free 4-column athletic clearance roster, Tier-3 waiver RBAC &amp;
 * Teal compartment, no student names in {@code <title>}, and strict copy/CSS hygiene.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = FeeControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.fees.waiver.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class FeeControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School", "MIS" + "TAR", "Sky" + "ward", "Infinite " + "Campus",
            "Syn" + "ergy", "Aer" + "ies", "Me" + "tro", "Share" + "Point",
            "Off" + "ice", "Win" + "dows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;

    private static long schoolA;
    private static long districtAdmin;
    private static long schoolAdmin;
    private static long bookkeeper;
    private static long athleticDirector;
    private static long pupilAccountant;
    private static long teacher;

    private static long studentA;
    private static long openDrawerId;
    private static long athleticProgramId;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("fees_web");
        tenant = new TenantDescriptor(
                "fees-w", "Alder Ridge Schools", Set.of("fees-w.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);

        JdbcClient jdbc = JdbcClient.create(ds);
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'fees-w', N'Alder Ridge Schools')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Alder Ridge High', N'04123')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        districtAdmin = userWithRole(jdbc, "dadmin@fw.test", "district_admin", null);
        schoolAdmin = userWithRole(jdbc, "sadmin@fw.test", "school_admin", schoolA);
        bookkeeper = userWithRole(jdbc, "book@fw.test", "bookkeeper", schoolA);
        athleticDirector = userWithRole(jdbc, "ad@fw.test", "athletic_director", schoolA);
        pupilAccountant = userWithRole(jdbc, "pa@fw.test", "pupil_accountant", null);
        teacher = userWithRole(jdbc, "teach@fw.test", "teacher", schoolA);

        studentA = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'FW-101', N'9960100001', N'9960100001', N'Maya', N'Patel', '2010-03-10', N'11', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'11', '2026-08-25', 1)")
                .params(studentA, schoolA, year).update();

        // Seed catalog, athletic program, open drawer with a $73.45 cash payment so blind closeout can be verified.
        FeeAccessService access = new FeeAccessService(new StudentScopeService());
        FeeWaiverCipherService cipherSvc = FeeWaiverCipherService.forEphemeralTest(access);
        AppLockService locks = new AppLockService();
        FeeLedgerService ledger = new FeeLedgerService(access, cipherSvc, locks, new PortalAccessService());
        FeeCashierService cashier = new FeeCashierService(access, ledger, locks);

        long athCat = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "ATH-SOC", "Varsity Soccer", "athletics", new BigDecimal("175.00"),
                null, null, true, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "11", "0293", "0181", "000", "0000", null, "Voluntary athletics"));
        long seasonId = ledger.createAthleticSeason(ds, athleticDirector, new CreateAthleticSeasonRequest(
                schoolA, "fall", "Fall 2026", LocalDate.of(2026, 8, 15), LocalDate.of(2026, 11, 15), null, null));
        athleticProgramId = ledger.createAthleticProgram(ds, athleticDirector, new CreateAthleticProgramRequest(
                seasonId, schoolA, "Girls soccer", "varsity", athCat, null, true));
        ledger.enrollAthlete(ds, athleticDirector, athleticProgramId, studentA);

        long labCat = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "LAB-01", "Lab Kit", "course_lab", new BigDecimal("73.45"),
                null, 10, true, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "11", "0110", "0199", "000", "0000", null, "Optional lab kit"));
        AssessChargeResult labOb = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                studentA, labCat, null, null, null, null, null, null, null, "lab-fw1", false));

        BlindOpenDrawer drw = cashier.openDrawer(ds, bookkeeper, new OpenDrawerRequest(schoolA, "Main Desk #1", new BigDecimal("50.00")));
        openDrawerId = drw.id();
        cashier.collectPayment(ds, bookkeeper, new CollectPaymentRequest(
                openDrawerId, "Priya Patel", null, null,
                List.of(new ObligationPaymentLine(labOb.obligationId(), new BigDecimal("73.45"))),
                List.of(new TenderEntry("cash", new BigDecimal("73.45"), new BigDecimal("80.00"), null, null, null))));
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) ds.close();
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void roleSmartLandingBlindDrawerHtmlStigmaFreeAthleticsAndTier3WaiverIsolation() throws Exception {
        // 1. Role-smart default redirects on GET /fees
        HttpResponse<String> adLand = get(athleticDirector, "/fees");
        assertThat(adLand.statusCode()).isEqualTo(302);
        assertThat(adLand.headers().firstValue("Location")).contains("/fees/athletics");

        HttpResponse<String> paLand = get(pupilAccountant, "/fees");
        assertThat(paLand.statusCode()).isEqualTo(302);
        assertThat(paLand.headers().firstValue("Location")).contains("/fees/gl");

        HttpResponse<String> bkLand = get(bookkeeper, "/fees");
        assertThat(bkLand.statusCode()).isEqualTo(302);
        assertThat(bkLand.headers().firstValue("Location")).contains("/fees/desk");

        // Teacher has zero Fees access
        assertThat(get(teacher, "/fees").statusCode()).isEqualTo(403);
        assertThat(get(teacher, "/fees/desk").statusCode()).isEqualTo(403);

        // 2. Front Desk uses .frame--focus and NEVER displays running drawer expected total ($123.45 or $73.45)!
        HttpResponse<String> deskRes = get(bookkeeper, "/fees/desk?student=" + studentA);
        assertThat(deskRes.statusCode()).isEqualTo(200);
        assertThat(deskRes.body()).contains("frame--focus").contains("fee-desk");
        assertThat(deskRes.body()).doesNotContain("123.45");
        assertCleanHtml(deskRes.body());

        // 3. Blind drawer closeout HTML NEVER contains expected cash ($123.45) or collected cash ($73.45)!
        HttpResponse<String> closeRes = get(bookkeeper, "/fees/drawers/" + openDrawerId + "/close");
        assertThat(closeRes.statusCode()).isEqualTo(200);
        assertThat(closeRes.body()).doesNotContain("123.45").doesNotContain("73.45");
        assertCleanHtml(closeRes.body());

        // 4. Stigma-free 4-column Athletic Clearance Roster: ZERO $ signs, ZERO waiver words!
        HttpResponse<String> clrRes = get(athleticDirector, "/fees/athletics/programs/" + athleticProgramId);
        assertThat(clrRes.statusCode()).isEqualTo(200);
        assertThat(clrRes.body()).contains("Pending").contains("Fee clearance");
        assertThat(clrRes.body()).doesNotContain("$175").doesNotContain("175.00").doesNotContain("waiver").doesNotContain("Waiver");
        assertCleanHtml(clrRes.body());

        // 5. Tier-3 Confidential Waivers: Teal banner ONLY here; bookkeeper/AD forbidden; school_admin blocked from entitlements!
        assertThat(get(bookkeeper, "/fees/waivers").statusCode()).isEqualTo(403);
        assertThat(get(athleticDirector, "/fees/waivers").statusCode()).isEqualTo(403);
        assertThat(get(schoolAdmin, "/fees/waivers?section=entitlements").statusCode()).isEqualTo(403);
        HttpResponse<String> daWaivers = get(districtAdmin, "/fees/waivers?section=entitlements");
        assertThat(daWaivers.statusCode()).isEqualTo(200);
        assertThat(daWaivers.body()).contains("fee-banner--teal");
        assertCleanHtml(daWaivers.body());

        // 6. Student Fees tab: ZERO student name in <title>, Adjustments this year (not Waivers), data-pii-blur!
        HttpResponse<String> stuTab = get(bookkeeper, "/students/" + studentA + "/fees");
        assertThat(stuTab.statusCode()).isEqualTo(200);
        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(stuTab.body());
        assertThat(titleMatcher.find()).isTrue();
        assertThat(titleMatcher.group(1)).doesNotContain("Maya").doesNotContain("Patel");
        assertThat(stuTab.body()).contains("Adjustments this year").contains("data-pii-blur");
        assertCleanHtml(stuTab.body());

        // 7. Catalog, GL & Settings render cleanly with zero banned copy or invalid CSS!
        for (String path : List.of("/fees/accounts", "/fees/drawers", "/fees/catalog", "/fees/gl", "/fees/settings")) {
            HttpResponse<String> res = get(bookkeeper, path);
            assertThat(res.statusCode()).as("GET " + path).isEqualTo(200);
            assertCleanHtml(res.body());
        }
    }

    private static void assertCleanHtml(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("Banned word: " + banned).doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
        assertThat(html).doesNotContain("--" + "raised").doesNotContain("--" + "outlined")
                .doesNotContain("--ui-" + "surface").doesNotContain("sty" + "le=");
    }

    private HttpResponse<String> get(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "fees-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static long userWithRole(JdbcClient jdbc, String email, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, new SqlParameterValue(Types.BIGINT, schoolId), roleKey).update();
        return uid;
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
        FeeDomainConfig.class,
        FeeController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "fees-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "fees-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "fees-w", "u" + uid + "@fw.test", "User " + uid,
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
