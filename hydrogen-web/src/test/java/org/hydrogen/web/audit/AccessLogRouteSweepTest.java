package org.hydrogen.web.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.audit.AccessLogEntry;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * The FERPA gate. Every route under a student-data prefix must say whether it is audited
 * ({@link AuditsStudentAccess}) or is not about students ({@link NonStudentEndpoint}), and an audited
 * request must leave a row in its own district's {@code dbo.access_log_entries}, whatever its status.
 *
 * <p>Runs the real web stack against a real SQL Server 2022 container with two districts.
 */
@Testcontainers
@SpringBootTest(
        classes = AccessLogRouteSweepTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off"})
class AccessLogRouteSweepTest {

    private static final String DB_A = "district_a";
    private static final String DB_B = "district_b";

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @BeforeAll
    static void migrateBothDistricts() throws SQLException {
        for (String db : List.of(DB_A, DB_B)) {
            try (Connection connection = DriverManager.getConnection(
                            SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                    Statement statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE " + db);
            }
        }
        new HydrogenMigrator().migrateAllDistricts(List.of(district("district-a", DB_A), district("district-b", DB_B)), 2);
    }

    // ---- the route sweep ------------------------------------------------------------------------

    @Test
    void everyStudentRouteOfTheTestAppIsAnnotated() {
        assertThat(AccessLogRouteSweep.violations(handlerMapping)).isEmpty();
        // The sweep has to have looked at something: the five protected routes of this test application.
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isEqualTo(5);

        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void everyProductionControllerUnderOrgHydrogenIsAnnotated() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        List<Class<?>> productionControllers = new ArrayList<>();
        for (var candidate : scanner.findCandidateComponents("org.hydrogen")) {
            Class<?> type = Class.forName(candidate.getBeanClassName());
            String codeSource = type.getProtectionDomain().getCodeSource() == null
                    ? ""
                    : type.getProtectionDomain().getCodeSource().getLocation().toString();
            if (!codeSource.contains("/classes/java/test") && !codeSource.contains("/test-classes")) {
                productionControllers.add(type);
            }
        }
        assertThat(productionControllers).isNotEmpty();

        RequestMappingHandlerMapping productionMapping = mappingOf(productionControllers.toArray(Class<?>[]::new));
        AccessLogRouteSweep.assertNoViolations(productionMapping);
    }

    @Test
    void anUnannotatedStudentsRouteFailsTheSweep() {
        RequestMappingHandlerMapping mapping = mappingOf(UnloggedController.class);

        List<AccessLogRouteSweep.Violation> violations = AccessLogRouteSweep.violations(mapping);

        assertThat(violations).extracting(AccessLogRouteSweep.Violation::route).containsExactlyInAnyOrder(
                "/students/unlogged", "/attendance", "/gradebook/{id}", "/special-ed/plans", "/api/v1/anything",
                "/students/blank-action", "/api/v1/blank-reason", "/api/v1/both");
        assertThat(violations).filteredOn(v -> v.route().equals("/students/unlogged"))
                .singleElement()
                .satisfies(v -> {
                    assertThat(v.handler()).contains("UnloggedController#unlogged");
                    assertThat(v.problem()).contains("@AuditsStudentAccess").contains("@NonStudentEndpoint");
                });
        assertThatThrownBy(() -> AccessLogRouteSweep.assertNoViolations(mapping))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("/students/unlogged")
                .hasMessageContaining("8 route(s)");
    }

    @Test
    void routesOutsideTheProtectedPrefixesAreLeftAlone() {
        // "/studentsfoo" only starts with the text "/students"; it is not under /students.
        assertThat(AccessLogRouteSweep.violations(mappingOf(UnrelatedController.class))).isEmpty();
        assertThat(AccessLogRouteSweep.protectedHandlerCount(mappingOf(UnrelatedController.class))).isZero();
    }

    @Test
    @SuppressWarnings("removal")
    void aPatternConditionRouteIsSweptToo() throws Exception {
        // An application that still matches with an AntPathMatcher gets PatternsRequestCondition, not PathPatterns.
        RequestMappingInfo.BuilderConfiguration antMatching = new RequestMappingInfo.BuilderConfiguration();
        antMatching.setPathMatcher(new AntPathMatcher());
        HandlerMethod handler = new HandlerMethod(new UnloggedController(), UnloggedController.class.getMethod("unlogged"));
        Map<RequestMappingInfo, HandlerMethod> handlers = new LinkedHashMap<>();
        handlers.put(RequestMappingInfo.paths("/students/legacy").options(antMatching).build(), handler);

        assertThat(handlers.keySet().iterator().next().getPathPatternsCondition()).isNull(); // the older condition kind
        assertThat(handlers.keySet().iterator().next().getPatternsCondition()).isNotNull();
        assertThat(AccessLogRouteSweep.violations(handlers))
                .extracting(AccessLogRouteSweep.Violation::route)
                .containsExactly("/students/legacy");
    }

    @Test
    void aWildcardRouteThatCouldServeAStudentPathMustBeAnnotated() {
        assertThat(AccessLogRouteSweep.violations(mappingOf(CatchAllController.class)))
                .extracting(AccessLogRouteSweep.Violation::route)
                .containsExactlyInAnyOrder("/{anything}/records", "/**");
    }

    // ---- the interceptor ------------------------------------------------------------------------

    @Test
    void anAuditedRequestWritesOneRowInItsOwnDistrictsDatabase() throws Exception {
        HttpResponse<String> response = get("district-a.test", "/students/1001/profile?ssn=never-logged", "7");

        assertThat(response.statusCode()).isEqualTo(200);
        Row row = awaitRow(DB_A, "/students/1001/profile");
        assertThat(row.userId()).isEqualTo(7L);
        assertThat(row.districtSlug()).isEqualTo("district-a");
        assertThat(row.action()).isEqualTo("students.profile.view");
        assertThat(row.path()).isEqualTo("/students/1001/profile"); // no query string: it can carry student data
        assertThat(row.httpStatus()).isEqualTo(200);
        assertThat(rows(DB_B, "/students/1001/profile")).isEmpty();
    }

    @Test
    void theRowGoesToTheDistrictThatMadeTheRequest() throws Exception {
        get("district-b.test", "/students/2002/profile", null);

        Row row = awaitRow(DB_B, "/students/2002/profile");
        assertThat(row.districtSlug()).isEqualTo("district-b");
        assertThat(row.userId()).isNull(); // nobody signed in: user_id is null
        assertThat(rows(DB_A, "/students/2002/profile")).isEmpty();
    }

    @Test
    void aClassLevelAnnotationAuditsEveryHandlerOfTheClass() throws Exception {
        get("district-a.test", "/attendance/today", null);

        assertThat(awaitRow(DB_A, "/attendance/today").action()).isEqualTo("attendance.access");
    }

    @Test
    void aRefusedRequestIsLoggedWithItsFailureStatus() throws Exception {
        HttpResponse<String> notFound = get("district-a.test", "/students/3003/missing", null);

        assertThat(notFound.statusCode()).isEqualTo(404);
        assertThat(awaitRow(DB_A, "/students/3003/missing").httpStatus()).isEqualTo(404);
        assertThat(rows(DB_A, "/error")).isEmpty();
    }

    @Test
    void aRequestThatBlowsUpIsLoggedAsA500() throws Exception {
        HttpResponse<String> failed = get("district-a.test", "/students/4004/boom", null);

        assertThat(failed.statusCode()).isEqualTo(500);
        assertThat(awaitRow(DB_A, "/students/4004/boom").httpStatus()).isEqualTo(500);
        assertThat(rows(DB_A, "/error")).isEmpty();
    }

    @Test
    void anOptedOutOrUnannotatedRouteWritesNothing() throws Exception {
        get("district-a.test", "/api/v1/status", null);
        get("district-a.test", "/other/ping", null);
        // A later audited request: once its row is there, the earlier requests have long finished.
        get("district-a.test", "/students/5005/profile", null);
        awaitRow(DB_A, "/students/5005/profile");

        assertThat(rows(DB_A, "/api/v1/status")).isEmpty();
        assertThat(rows(DB_A, "/other/ping")).isEmpty();
    }

    @Test
    void theRepositoryTruncatesAPathTooLongForTheColumn() throws Exception {
        TenantPoolManager pools = new TenantPoolManager(4, 2);
        try {
            String longPath = "/students/" + "x".repeat(2500);
            new AccessLogRepository().record(pools.primaryFor(district("district-a", DB_A)),
                    new AccessLogEntry(null, "district-a", "students.long", longPath, 200));

            Row row = awaitRow(DB_A, longPath.substring(0, 2000));
            assertThat(row.path()).hasSize(2000);
        } finally {
            pools.close();
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private HttpResponse<String> get(String host, String pathAndQuery, String userId) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
                .header("X-Forwarded-Host", host);
        if (userId != null) {
            request.header("X-Test-User", userId);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The row is written as the request completes, which can be just after the client has its answer. */
    private static Row awaitRow(String database, String path) throws SQLException {
        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> !rows(database, path).isEmpty());
        List<Row> rows = rows(database, path);
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    private static List<Row> rows(String database, String path) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT user_id, district_slug, action, path, http_status FROM dbo.access_log_entries WHERE path = ?")) {
            statement.setString(1, path);
            List<Row> rows = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    long userId = result.getLong(1);
                    Long user = result.wasNull() ? null : userId;
                    int status = result.getInt(5);
                    rows.add(new Row(user, result.getString(2), result.getString(3), result.getString(4),
                            result.wasNull() ? null : status));
                }
            }
            return rows;
        }
    }

    private record Row(Long userId, String districtSlug, String action, String path, Integer httpStatus) {}

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"), jdbcUrl(database), null,
                SQL_SERVER.getUsername(), SQL_SERVER.getPassword(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    /** A request mapping registry holding only the routes of {@code controllers}, built without instantiating them. */
    private static RequestMappingHandlerMapping mappingOf(Class<?>... controllers) {
        GenericWebApplicationContext context = new GenericWebApplicationContext();
        for (Class<?> controller : controllers) {
            RootBeanDefinition bd = new RootBeanDefinition(controller);
            bd.setLazyInit(true);
            context.registerBeanDefinition(controller.getName(), bd);
        }
        context.refresh();
        RequestMappingHandlerMapping mapping = new RequestMappingHandlerMapping();
        mapping.setApplicationContext(context);
        mapping.afterPropertiesSet();
        return mapping;
    }

    // ---- the controllers the sweep looks at -------------------------------------------------------

    @RestController
    @RequestMapping("/students")
    static class StudentsController {

        @GetMapping("/{id}/profile")
        @AuditsStudentAccess(action = "students.profile.view")
        String profile(HttpServletRequest request) {
            String user = request.getHeader("X-Test-User");
            if (user != null) {
                request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, Long.parseLong(user));
            }
            return "ok";
        }

        @GetMapping("/{id}/missing")
        @AuditsStudentAccess("students.missing")
        String missing() {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }

        @GetMapping("/{id}/boom")
        @AuditsStudentAccess("students.boom")
        String boom() {
            throw new IllegalStateException("boom");
        }
    }

    @RestController
    @RequestMapping("/attendance")
    @AuditsStudentAccess(action = "attendance.access")
    static class AttendanceController {

        @GetMapping("/today")
        String today() {
            return "ok";
        }
    }

    @RestController
    static class ApiController {

        @GetMapping("/api/v1/status")
        @NonStudentEndpoint(reason = "Liveness only; returns no student data")
        String status() {
            return "up";
        }
    }

    @RestController
    static class OtherController {

        @GetMapping("/other/ping")
        String ping() {
            return "pong";
        }
    }

    /** Everything wrong a route under a student prefix can be. Never registered in the application. */
    @RestController
    static class UnloggedController {

        @GetMapping("/students/unlogged")
        public String unlogged() {
            return "leak";
        }

        @GetMapping("/attendance")
        String attendance() {
            return "leak";
        }

        @GetMapping("/gradebook/{id}")
        String gradebook() {
            return "leak";
        }

        @GetMapping("/special-ed/plans")
        String plans() {
            return "leak";
        }

        @GetMapping("/api/v1/anything")
        String anything() {
            return "leak";
        }

        @GetMapping("/students/blank-action")
        @AuditsStudentAccess(action = " ")
        String blankAction() {
            return "leak";
        }

        @GetMapping("/api/v1/blank-reason")
        @NonStudentEndpoint(reason = "")
        String blankReason() {
            return "leak";
        }

        @GetMapping("/api/v1/both")
        @AuditsStudentAccess(action = "x.y")
        @NonStudentEndpoint(reason = "contradiction")
        String both() {
            return "leak";
        }
    }

    @RestController
    static class UnrelatedController {

        @GetMapping("/studentsfoo")
        String foo() {
            return "ok";
        }

        @GetMapping("/api/v10/x")
        String x() {
            return "ok";
        }

        @GetMapping("/healthz")
        String health() {
            return "ok";
        }
    }

    @RestController
    static class CatchAllController {

        @GetMapping("/{anything}/records")
        String records() {
            return "leak";
        }

        @GetMapping("/**")
        String all() {
            return "leak";
        }
    }

    // ---- the application under test ----------------------------------------------------------------

    /** No default DataSource: each district's database comes from the TenantPoolManager. */
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({StudentsController.class, AttendanceController.class, ApiController.class, OtherController.class,
            AccessLogWebConfig.class, AccessLogRepository.class})
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(16, 4);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants =
                    List.of(district("district-a", DB_A), district("district-b", DB_B));
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenants.stream().filter(t -> t.hostnames().contains(normalizedHost)).findFirst();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenants.stream().filter(t -> t.slug().equals(slug)).findFirst();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return tenants;
                }
            };
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }
    }
}
