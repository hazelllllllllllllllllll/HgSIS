package org.hydrogen.web.setup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The first-run {@code /setup} wizard against the real web stack and a real SQL Server 2022 container.
 *
 * <p>The application under test has <em>no districts at all</em> (an empty registry): that is the state a
 * fresh install is in, and the routing filter would answer 404 to everything if {@code /setup} were not
 * let through. Every request comes from 127.0.0.1, exactly as IIS delivers it, so the peer address is
 * worthless as proof and only the token counts.
 *
 * <p>Finishing setup is permanent for the life of the shared Spring context, so the one test that does it
 * runs last (see {@link Order}).
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = SetupControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off", "hydrogen.setup.enabled=true"})
class SetupControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint",
            "Office", "Windows");

    private static final Path SETUP_DIR = newSetupDir();
    private static final Path TOKEN_FILE = SETUP_DIR.resolve("setup-token.txt");
    private static final Path LOCK_FILE = SETUP_DIR.resolve("setup.lock");

    private static String dbSingle;
    private static String dbBad;
    private static String dbCheck;
    private static String dbCtl;
    private static String dbOps;
    private static String dbDirect;

    @Value("${local.server.port}")
    int port;

    @DynamicPropertySource
    static void setupProperties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.setup.token-file", () -> TOKEN_FILE.toString());
    }

    @BeforeAll
    static void createDatabases() {
        dbSingle = SharedSqlServer.createDatabase("setup_single");
        dbBad = SharedSqlServer.createDatabase("setup_bad");
        dbCheck = SharedSqlServer.createDatabase("setup_check");
        dbCtl = SharedSqlServer.createDatabase("setup_ctl");
        dbOps = SharedSqlServer.createDatabase("setup_ops");
        dbDirect = SharedSqlServer.createDatabase("setup_direct");
    }

    @AfterAll
    static void cleanup() {
        for (String db : List.of(dbSingle, dbBad, dbCheck, dbCtl, dbOps, dbDirect)) {
            SharedSqlServer.dropDatabaseQuietly(db);
        }
    }

    // ---- the page ---------------------------------------------------------------------------------

    @Test
    @Order(1)
    void theWizardPageIsServedWithNoDistrictAndNoSignIn() throws Exception {
        HttpResponse<String> response = get("/setup");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("text/html"));
        assertThat(response.headers().firstValue("Cache-Control")).hasValueSatisfying(v -> assertThat(v).contains("no-store"));
        String html = response.body();
        assertThat(html).startsWith("<!DOCTYPE html>");
        assertThat(html).containsPattern("<form[^>]*method=\"post\"[^>]*action=\"/setup/test-db\"|<form[^>]*action=\"/setup/test-db\"[^>]*method=\"post\"");
        assertThat(html).contains("name=\"token\"").contains("name=\"mode\"").contains("name=\"host\"")
                .contains("name=\"database\"").contains("name=\"username\"").contains("name=\"password\"");
        assertThat(html).contains("formaction=\"/setup/initialize\"");
        assertThat(html).containsPattern("<input[^>]*type=\"password\"[^>]*name=\"password\"|<input[^>]*name=\"password\"[^>]*type=\"password\"");
        assertThat(html).containsPattern("<label[^>]*for=\"token\"");
        // The design system's type, as on every other page.
        assertThat(html).contains("font-family: \"Selawik\", \"Segoe UI\", sans-serif;");
    }

    @Test
    @Order(2)
    void thePageNeverContainsTheToken() throws Exception {
        assertThat(get("/setup").body()).doesNotContain(token());
    }

    @Test
    @Order(3)
    void theRenderedPageNamesNoOtherProduct() throws Exception {
        String lower = get("/setup").body().toLowerCase(Locale.ROOT);

        for (String word : BANNED_WORDS) {
            assertThat(lower).as("page contains " + word).doesNotContain(word.toLowerCase(Locale.ROOT));
        }
    }

    @Test
    @Order(4)
    void everythingElseStillNeedsADistrictHost() throws Exception {
        assertThat(get("/students/1").statusCode()).isEqualTo(404);
        assertThat(get("/setup/").statusCode()).isEqualTo(404);
        assertThat(get("/setupx").statusCode()).isEqualTo(404);
    }

    // ---- Review Focus #2: loopback is not proof, only the token is -------------------------------

    @Test
    @Order(10)
    void testDbWithoutATokenIs403FromLoopback() throws Exception {
        HttpResponse<String> response = post("/setup/test-db", form(connection(dbCheck)));

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).doesNotContain("Connected");
    }

    @Test
    @Order(11)
    void testDbWithAWrongTokenIs403() throws Exception {
        for (String wrong : List.of("", "0".repeat(64), token() + "x", token().substring(1))) {
            Map<String, String> fields = connection(dbCheck);
            fields.put("token", wrong);

            assertThat(post("/setup/test-db", form(fields)).statusCode()).as("token '%s'", wrong).isEqualTo(403);
        }
    }

    @Test
    @Order(12)
    void initializeWithoutAValidTokenIs403AndTouchesNothing() throws Exception {
        assertThat(post("/setup/initialize", form(withSlug(connection(dbSingle)))).statusCode()).isEqualTo(403);
        Map<String, String> wrong = withSlug(connection(dbSingle));
        wrong.put("token", "0".repeat(64));

        assertThat(post("/setup/initialize", form(wrong)).statusCode()).isEqualTo(403);
        assertThat(tableCount(dbSingle)).as("the database is untouched").isZero();
    }

    @Test
    @Order(13)
    void aForwardedHostHeaderDoesNotOpenAnything() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/setup/test-db"))
                .header("X-Forwarded-Host", "sis.district.example")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(connection(dbCheck))))
                .build();

        assertThat(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
                .isEqualTo(403);
    }

    @Test
    @Order(14)
    void aTokenInTheQueryStringIsRefusedSoItNeverLandsInALog() throws Exception {
        HttpResponse<String> response = post("/setup/test-db?token=" + token(), form(connection(dbCheck)));

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).doesNotContain("Connected");
    }

    // ---- test-db ----------------------------------------------------------------------------------

    @Test
    @Order(20)
    void testDbWithTheTokenConnectsAndReportsRowVersioningOffOnAFreshDatabase() throws Exception {
        Map<String, String> fields = connection(dbCheck);
        fields.put("token", token());

        HttpResponse<String> response = post("/setup/test-db", form(fields));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("Connected to " + dbCheck);
        assertThat(response.body()).containsPattern("Row versioning[^<]*:\\s*off");
        assertThat(response.body()).doesNotContain(SharedSqlServer.password());
        assertThat(response.body()).doesNotContain(token());
        assertThat(rowVersioningOn(dbCheck)).as("test-db only looks").isFalse();
    }

    @Test
    @Order(21)
    void testDbSaysSoWhenTheLoginIsRefusedAndNeverEchoesThePassword() throws Exception {
        Map<String, String> fields = connection(dbCheck);
        fields.put("password", "definitely-wrong-Pa55word");
        fields.put("token", token());

        HttpResponse<String> response = post("/setup/test-db", form(fields));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("Could not connect");
        assertThat(response.body()).doesNotContain("definitely-wrong-Pa55word");
    }

    @Test
    @Order(22)
    void inputThatCouldBendTheConnectionStringIsRefusedBeforeAnyConnection() throws Exception {
        for (String[] bad : new String[][] {
            {"database", "x;trustServerCertificate=false"},
            {"database", "x\ny"},
            {"host", "localhost;integratedSecurity=true"},
            {"host", "a b"},
            {"port", "0"},
            {"port", "70000"},
            {"port", "abc"},
            {"mode", "everything"}}) {
            Map<String, String> fields = connection(dbCheck);
            fields.put("token", token());
            fields.put(bad[0], bad[1]);

            HttpResponse<String> response = post("/setup/test-db", form(fields));

            assertThat(response.statusCode()).as("%s=%s", bad[0], bad[1]).isEqualTo(400);
        }
    }

    // ---- initialize that fails leaves setup open --------------------------------------------------

    @Test
    @Order(30)
    void initializeWithBadCredentialsFailsCleanlyAndSetupStaysOpenForARetry() throws Exception {
        Map<String, String> fields = withSlug(connection(dbBad));
        fields.put("password", "definitely-wrong-Pa55word");
        fields.put("token", token());

        HttpResponse<String> response = post("/setup/initialize", form(fields));

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("Setup did not finish").doesNotContain("definitely-wrong-Pa55word");
        assertThat(LOCK_FILE).doesNotExist();
        assertThat(TOKEN_FILE).exists();
        assertThat(get("/setup").statusCode()).isEqualTo(200);
        assertThat(tableCount(dbBad)).isZero();
    }

    @Test
    @Order(31)
    void aSlugThatIsNotADnsLabelIsRefused() throws Exception {
        Map<String, String> fields = withSlug(connection(dbBad));
        fields.put("slug", "Not A Slug!");
        fields.put("token", token());

        assertThat(post("/setup/initialize", form(fields)).statusCode()).isEqualTo(400);
        assertThat(LOCK_FILE).doesNotExist();
    }

    // ---- the migration itself (called directly: the HTTP success path locks the whole context) -----

    @Test
    @Order(40)
    void initializingASingleDistrictMigratesItAndTurnsRowVersioningOn() throws Exception {
        SetupDatabase.Target target = new SetupDatabase.Target(
                SharedSqlServer.host(), SharedSqlServer.mappedPort(), dbDirect,
                SharedSqlServer.username(), SharedSqlServer.password(), true);

        new SetupDatabase().initializeSingle("direct-district", target);

        assertThat(rowVersioningOn(dbDirect)).isTrue();
        assertThat(tableExists(dbDirect, "flyway_schema_history")).isTrue();
        assertThat(tableExists(dbDirect, "students")).isTrue();
        assertThat(tableExists(dbDirect, "live_events")).as("the ops tables live in the district database in single mode").isTrue();
    }

    @Test
    @Order(41)
    void initializingMultiModeMigratesTheControlAndOpsDatabases() throws Exception {
        SetupDatabase.Target control = new SetupDatabase.Target(
                SharedSqlServer.host(), SharedSqlServer.mappedPort(), dbCtl,
                SharedSqlServer.username(), SharedSqlServer.password(), true);
        SetupDatabase.Target ops = new SetupDatabase.Target(
                SharedSqlServer.host(), SharedSqlServer.mappedPort(), dbOps,
                SharedSqlServer.username(), SharedSqlServer.password(), true);

        new SetupDatabase().initializeMulti(control, ops);

        assertThat(tableExists(dbCtl, "flyway_schema_history")).isTrue();
        assertThat(tableExists(dbOps, "live_events")).isTrue();
        assertThat(tableExists(dbCtl, "students")).as("no district tables in the control database").isFalse();
    }

    @Test
    @Order(42)
    void aTargetCannotCarryAnythingThatBendsTheUrl() {
        assertThatThrownBy(() -> new SetupDatabase.Target("h;x=1", 1433, "db", "u", "p", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SetupDatabase.Target("h", 1433, "db;x=1", "u", "p", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SetupDatabase.Target("h", 0, "db", "u", "p", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SetupDatabase.Target("h", 1433, "db", "", "p", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new SetupDatabase.Target("h", 1433, "db", "u", "p", false).jdbcUrl())
                .isEqualTo("jdbc:sqlserver://h:1433;databaseName=db;encrypt=true;trustServerCertificate=false;loginTimeout=10");
        SetupDatabase.Target integrated = new SetupDatabase.Target("h", 1433, "db", "", "", true, true);
        assertThat(integrated.jdbcUrl())
                .isEqualTo("jdbc:sqlserver://h:1433;databaseName=db;encrypt=true;trustServerCertificate=true;integratedSecurity=true;loginTimeout=10");
        assertThat(integrated.username()).isNull();
        assertThat(integrated.password()).isNull();
        assertThat(integrated.toString()).contains("auth=integrated");
    }

    @Test
    @Order(44)
    void testDbSupportsIntegratedSecurityWhenExplicitlySelectedOnIntegratedHosts() throws Exception {
        String configuredUrl = System.getProperty("hydrogen.test.sqlserver.url",
                System.getenv(SharedSqlServer.EXTERNAL_URL_ENV) == null ? "" : System.getenv(SharedSqlServer.EXTERNAL_URL_ENV));
        assumeTrue(configuredUrl.toLowerCase(Locale.ROOT).contains("integratedsecurity=true"),
                "Integrated security SQL Server host");
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("mode", "single");
        fields.put("host", SharedSqlServer.host());
        fields.put("port", String.valueOf(SharedSqlServer.mappedPort()));
        fields.put("database", dbCheck);
        fields.put("integratedSecurity", "true");
        fields.put("trustServerCertificate", "true");
        fields.put("token", token());

        HttpResponse<String> response = post("/setup/test-db", form(fields));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("Connected to " + dbCheck);
    }

    @Test
    @Order(43)
    void aTargetNeverPrintsItsPassword() {
        assertThat(new SetupDatabase.Target("h", 1433, "db", "u", "hunter2-secret", true).toString())
                .doesNotContain("hunter2-secret");
    }

    // ---- finishing is permanent (must be the last HTTP test) ---------------------------------------

    @Test
    @Order(99)
    void initializeWithTheTokenMigratesLocksSetupAndEveryLaterRequestIs404() throws Exception {
        String token = token();
        Map<String, String> fields = withSlug(connection(dbSingle));
        fields.put("token", token);

        HttpResponse<String> response = post("/setup/initialize", form(fields));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("Setup is complete").doesNotContain(token).doesNotContain(SharedSqlServer.password());
        assertThat(rowVersioningOn(dbSingle)).isTrue();
        assertThat(tableExists(dbSingle, "students")).isTrue();
        assertThat(LOCK_FILE).exists();
        assertThat(TOKEN_FILE).doesNotExist();

        // The old token, a missing token and a wrong one all meet the same 404: nothing says setup ever existed.
        assertThat(get("/setup").statusCode()).isEqualTo(404);
        Map<String, String> again = connection(dbCheck);
        again.put("token", token);
        assertThat(post("/setup/test-db", form(again)).statusCode()).isEqualTo(404);
        assertThat(post("/setup/initialize", form(withSlug(again))).statusCode()).isEqualTo(404);
        assertThat(post("/setup/initialize", form(withSlug(connection(dbCheck)))).statusCode()).isEqualTo(404);
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static Path newSetupDir() {
        try {
            return Files.createTempDirectory("hydrogen-setup-test");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String token() throws Exception {
        return Files.readString(TOKEN_FILE, StandardCharsets.UTF_8).trim();
    }

    private static Map<String, String> connection(String database) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("mode", "single");
        fields.put("host", SharedSqlServer.host());
        fields.put("port", String.valueOf(SharedSqlServer.mappedPort()));
        fields.put("database", database);
        fields.put("username", SharedSqlServer.username());
        fields.put("password", SharedSqlServer.password());
        fields.put("trustServerCertificate", "true");
        return fields;
    }

    private static Map<String, String> withSlug(Map<String, String> fields) {
        fields.put("slug", "first-district");
        return fields;
    }

    private static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Accept", "text/html")
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "text/html")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static boolean rowVersioningOn(String database) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery(
                        "SELECT is_read_committed_snapshot_on FROM sys.databases WHERE name = '" + database + "'")) {
            row.next();
            return row.getBoolean(1);
        }
    }

    private static int tableCount(String database) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery("SELECT COUNT(*) FROM sys.tables")) {
            row.next();
            return row.getInt(1);
        }
    }

    private static boolean tableExists(String database, String table) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                var statement = connection.prepareStatement("SELECT COUNT(*) FROM sys.tables WHERE name = ?")) {
            statement.setString(1, table);
            try (ResultSet row = statement.executeQuery()) {
                row.next();
                return row.getInt(1) > 0;
            }
        }
    }

    // ---- the application under test --------------------------------------------------------------

    /** No districts and no default DataSource: a fresh install, before setup has run. */
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({SetupController.class, SetupTokenService.class})
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of();
                }
            };
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")), true);
        }
    }
}
