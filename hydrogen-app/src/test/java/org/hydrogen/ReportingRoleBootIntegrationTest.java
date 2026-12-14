package org.hydrogen;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Boots the real {@link HydrogenApplication} as a pure {@code --hydrogen.roles=reporting} node and proves it is a
 * working Data Workspace server that is nothing else: it binds each district from the host name, signs people in and
 * keeps their sessions, writes the FERPA access log, honours Privacy Blur and serves {@code /data} (running real SQL as
 * {@code sis_query} scoped to the person's schools), while every web-only screen, above all the ones that write student
 * records, is not there at all.
 */
@ActiveProfiles("conformance")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = HydrogenApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.main.banner-mode=off",
            "hydrogen.roles=reporting"
        })
class ReportingRoleBootIntegrationTest {

    private static final String HOST_A = "district-a.localtest.me";
    private static final String HOST_B = "district-b.localtest.me";

    private static String dbPrefix;
    private static DevSeedRunner seededRunner;
    private static TenantPoolManager appPools;

    @Value("${local.server.port}")
    int port;

    @Autowired
    ApplicationContext context;

    @Autowired
    void captureLifecycleBeans(DevSeedRunner runner, TenantPoolManager pools) {
        seededRunner = runner;
        appPools = pools;
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        if (dbPrefix == null) {
            dbPrefix = SharedSqlServer.uniqueIdentifier("repboot") + "_";
        }
        registry.add("HYDROGEN_SQL_URL", SharedSqlServer::serverJdbcUrl);
        registry.add("HYDROGEN_SQL_USER", SharedSqlServer::username);
        registry.add("HYDROGEN_SQL_PASSWORD", SharedSqlServer::password);
        registry.add("hydrogen.conformance.db-prefix", () -> dbPrefix);
        registry.add("hydrogen.conformance.seed-count", () -> "0");
    }

    @BeforeAll
    static void ensureSqlServerReady() {
        SharedSqlServer.serverJdbcUrl();
    }

    @AfterAll
    static void dropPrefixedDatabases() {
        if (appPools != null) {
            appPools.close();
            appPools = null;
        }
        if (seededRunner != null) {
            seededRunner.close();
            seededRunner = null;
        }
        if (dbPrefix != null) {
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + DevSeedRunner.CONTROL_DB);
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + DevSeedRunner.OPS_DB);
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "district_a");
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "district_b");
        }
    }

    @Test
    void aReportingNodeHasTheSignInAndDataWorkspaceBeansAndNoneOfTheWebOnlyScreens() {
        for (String type : List.of(
                "org.hydrogen.web.dataworkspace.DataWorkspaceController",
                "org.hydrogen.web.security.SignInController",
                "org.hydrogen.web.security.HydrogenSecurityConfig",
                "org.hydrogen.web.security.HydrogenSessionConfig",
                "org.hydrogen.web.audit.AccessLogWebConfig",
                "org.hydrogen.web.tenancy.DistrictRoutingFilter",
                "org.hydrogen.web.ui.PrivacyBlurFilter",
                "org.hydrogen.web.ui.RootController")) {
            assertThat(beanOf(type)).as("a reporting node must run %s", type).isTrue();
        }
        for (String type : List.of(
                "org.hydrogen.web.students.StudentsController",
                "org.hydrogen.web.students.StudentGuardiansController",
                "org.hydrogen.web.students.StudentEnrollmentsController",
                "org.hydrogen.web.gradebook.GradebookController",
                "org.hydrogen.web.transcripts.StudentTranscriptsController",
                "org.hydrogen.web.sped.SpedController",
                "org.hydrogen.web.outreach.OutreachController",
                "org.hydrogen.web.attendance.ClerkAttendanceController",
                "org.hydrogen.web.scheduling.SchedulingController",
                "org.hydrogen.web.district.RolesController",
                "org.hydrogen.web.home.HomeController",
                "org.hydrogen.web.portals.PortalController",
                "org.hydrogen.web.api.ApiV1Controller")) {
            assertThat(beanOf(type)).as("a reporting node must NOT run the web-only %s", type).isFalse();
        }
    }

    @Test
    void districtsAreBoundSignInLandsInTheWorkspaceAndSqlIsScopedToTheirSchools() throws Exception {
        BootTestBrowser anonymous = new BootTestBrowser(port, HOST_A);
        HttpResponse<String> gated = anonymous.get("/data");
        assertThat(gated.statusCode()).isEqualTo(302);
        assertThat(gated.headers().firstValue("Location").orElse("")).endsWith("/sign-in");
        assertThat(anonymous.get("/").headers().firstValue("Location").orElse("")).endsWith("/sign-in");

        // An unknown host is a bare 404: the district filter really runs on this node.
        assertThat(new BootTestBrowser(port, "unknown.localtest.me").get("/sign-in").statusCode()).isEqualTo(404);

        BootTestBrowser registrar = new BootTestBrowser(port, HOST_A);
        HttpResponse<String> page = registrar.get("/sign-in");
        assertThat(page.statusCode()).isEqualTo(200);
        HttpResponse<String> signedIn = registrar.post(
                "/_conformance/dev-sign-in", Map.of("_csrf", BootTestBrowser.csrf(page.body()), "email", "registrar.a@a.test"));
        assertThat(signedIn.statusCode()).isEqualTo(302);
        assertThat(signedIn.headers().firstValue("Location").orElse("")).endsWith("/data");
        assertThat(registrar.get("/").headers().firstValue("Location").orElse("")).endsWith("/data");

        HttpResponse<String> workspace = registrar.get("/data");
        assertThat(workspace.statusCode()).isEqualTo(200);
        assertThat(workspace.body()).contains("Active students by grade");

        HttpResponse<String> ran = registrar.postWithTokenFrom("/data", "/data/run", Map.of("sql", "SELECT * FROM reporting.students_v"));
        assertThat(ran.statusCode()).isEqualTo(200);
        assertThat(ran.body()).contains("Hernandez").contains("Plainwell").doesNotContain("Brooks");

        BootTestBrowser adminB = new BootTestBrowser(port, HOST_B);
        adminB.quickSignIn("admin@b.test");
        HttpResponse<String> ranB = adminB.postWithTokenFrom("/data", "/data/run", Map.of("sql", "SELECT * FROM reporting.students_v"));
        assertThat(ranB.body()).contains("Patel").doesNotContain("Hernandez");

        // A teacher has no data.query permission: the workspace refuses, as on a web node.
        BootTestBrowser teacher = new BootTestBrowser(port, HOST_A);
        teacher.quickSignIn("teacher.a@a.test");
        assertThat(teacher.get("/data").statusCode()).isEqualTo(403);
    }

    @Test
    void webOnlyScreensAreNotServedAndTheAccessLogAndPrivacyBlurWorkOnTheReportingNode() throws Exception {
        BootTestBrowser admin = new BootTestBrowser(port, HOST_A);
        admin.quickSignIn("admin@a.test");
        for (String path : List.of("/home", "/students", "/students/1/record", "/gradebook", "/sped", "/outreach",
                "/scheduling", "/district/roles", "/students/1/transcript")) {
            assertThat(admin.get(path).statusCode()).as("%s must not exist on a reporting node", path).isEqualTo(404);
        }

        assertThat(admin.get("/data").statusCode()).isEqualTo(200);
        assertThat(accessLogRows("viewed_data_workspace", "/data"))
                .as("the FERPA access log must record the Data Workspace view on a reporting node")
                .isGreaterThanOrEqualTo(1);

        // Privacy Blur: the cookie is read on this node and the page comes back blurred from the first byte.
        HttpResponse<String> plain = admin.get("/data");
        assertThat(plain.body()).doesNotContain("is-privacy-blurred");
        HttpResponse<String> blurred = admin.getWithCookieHeader("/data", admin.cookieHeader() + "; hydrogen_privacy_blur=1");
        assertThat(blurred.statusCode()).isEqualTo(200);
        assertThat(blurred.body()).contains("is-privacy-blurred");
    }

    private boolean beanOf(String className) {
        try {
            return context.getBeanNamesForType(Class.forName(className)).length > 0;
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Renamed or removed? " + className, e);
        }
    }

    private static long accessLogRows(String action, String path) throws Exception {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(dbPrefix + "district_a"), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'" + action
                        + "' AND path = N'" + path + "'")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
