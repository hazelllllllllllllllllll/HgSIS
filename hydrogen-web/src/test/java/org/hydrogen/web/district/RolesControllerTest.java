package org.hydrogen.web.district;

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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.filter.OncePerRequestFilter;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * The district role administration pages, through the real web stack on a real SQL Server 2022 with two
 * districts. The signed-in person is set by a test-only filter that stands in for sign-in, which another
 * milestone builds: it copies the {@code X-Test-User} header into the request attribute the access log reads.
 */
@Testcontainers
@SpringBootTest(
        classes = RolesControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off"})
class RolesControllerTest {

    private static final String DB_A = "roles_district_a";
    private static final String DB_B = "roles_district_b";

    /** Words the product must never print, as in B3cShellAndCopyHygieneTest. */
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint",
            "Office", "Windows");

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    @Value("${local.server.port}")
    int port;

    private static final long DISTRICT_ADMIN = 1;
    private static final long SCHOOL_ADMIN = 2;
    private static final long TEACHER = 3;
    private static final long OUTSIDER = 4;
    private static final long NEW_HIRE = 5;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        for (String db : List.of(DB_A, DB_B)) {
            try (Connection connection = DriverManager.getConnection(
                            SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                    Statement statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE " + db);
            }
        }
        new HydrogenMigrator().migrateAllDistricts(
                List.of(district("district-a", DB_A), district("district-b", DB_B)), 2);
        for (String db : List.of(DB_A, DB_B)) {
            execute(db, """
                    INSERT INTO dbo.districts (slug, name) VALUES (N'd', N'District');
                    INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Alder Ridge High School');
                    INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Birchwood Middle School');
                    INSERT INTO dbo.users (email, display_name) VALUES
                        (N'admin@example.test', N'Dana Admin'), (N'school.admin@example.test', N'Sam School'),
                        (N'teacher@example.test', N'Terry Teacher'), (N'outsider@example.test', N'Olive Outsider'),
                        (N'new.hire@example.test', N'Nia Newhire');
                    INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                        SELECT 1, id, NULL FROM dbo.roles WHERE role_key = N'district_admin';
                    INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                        SELECT 2, id, 1 FROM dbo.roles WHERE role_key = N'school_admin';
                    INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                        SELECT 3, id, 1 FROM dbo.roles WHERE role_key = N'teacher';
                    """);
        }
    }

    // ---- who may open the pages -----------------------------------------------------------------------

    @Test
    void anUnauthenticatedRequestGets401AndNothingIsRevealed() throws Exception {
        for (String path : List.of("/district/roles", "/district/roles/1/edit")) {
            HttpResponse<String> response = get("district-a.test", path, null);
            assertThat(response.statusCode()).as(path).isEqualTo(401);
            assertThat(response.body()).doesNotContain("District admin");
        }
        assertThat(post("district-a.test", "/district/roles", null, Map.of("name", "X", "reach", "none")).statusCode())
                .isEqualTo(401);
        assertThat(post("district-a.test", "/district/role-assignments", null, Map.of()).statusCode()).isEqualTo(401);
    }

    @Test
    void aTeacherAndAPersonWithNoRoleGet403OnEveryRoute() throws Exception {
        for (long user : List.of(TEACHER, OUTSIDER)) {
            assertThat(get("district-a.test", "/district/roles", user).statusCode()).as("list " + user).isEqualTo(403);
            assertThat(get("district-a.test", "/district/roles/1/edit", user).statusCode()).as("edit " + user)
                    .isEqualTo(403);
            assertThat(post("district-a.test", "/district/roles", user,
                    Map.of("name", "Sneaky", "reach", "none")).statusCode()).as("create " + user).isEqualTo(403);
            assertThat(post("district-a.test", "/district/roles/1/permissions", user,
                    Map.of("reach", "none")).statusCode()).as("permissions " + user).isEqualTo(403);
        }
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.roles WHERE name = N'Sneaky'")).isZero();
    }

    // ---- the list and edit pages ----------------------------------------------------------------------

    @Test
    void theRoleListIsTheB3cShellWithTheTenBuiltInRoles() throws Exception {
        HttpResponse<String> response = get("district-a.test", "/district/roles", DISTRICT_ADMIN);
        String html = response.body();

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("text/html"));
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(html).startsWith("<!DOCTYPE html>").contains("data-b3c-shell").contains("<h1");
        assertThat(html).contains("/css/b3c.css");
        for (String name : List.of("District admin", "Data admin", "School admin", "Registrar", "Counselor",
                "Attendance clerk", "Case manager", "SpEd director", "Teacher", "Pupil accountant")) {
            assertThat(html).as(name).contains(name);
        }
        assertThat(html).contains("Built in").contains("Own classes").contains("IEP caseload");
        assertThat(html).containsPattern("<form[^>]*method=\"post\"[^>]*action=\"/district/roles\"");
        assertThat(bannedWordsIn(html)).isEmpty();
    }

    @Test
    void theEditPageShowsEveryPermissionByAreaWithTheRolesOwnChecked() throws Exception {
        long registrar = count(DB_A, "SELECT id FROM dbo.roles WHERE role_key = N'registrar'");
        HttpResponse<String> response = get("district-a.test", "/district/roles/" + registrar + "/edit", DISTRICT_ADMIN);
        String html = response.body();

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(html).contains("Registrar").contains("Attendance").contains("Transcripts").contains("To-Dos");
        assertThat(checkboxes(html, "permissions")).hasSize(46);
        assertThat(checkedValues(html, "permissions")).contains("transcripts.edit", "students.edit_details")
                .doesNotContain("sped.manage_iep", "roles.edit");
        assertThat(html).containsPattern("name=\"rowVersion\"");
        assertThat(html).containsPattern("<select[^>]*name=\"reach\"");
        assertThat(bannedWordsIn(html)).isEmpty();
    }

    @Test
    void anUnknownRoleIs404() throws Exception {
        assertThat(get("district-a.test", "/district/roles/987654/edit", DISTRICT_ADMIN).statusCode()).isEqualTo(404);
    }

    // ---- creating and editing roles -------------------------------------------------------------------

    @Test
    void aDistrictAdminCreatesARoleAndEditsItsPermissionsAndReach() throws Exception {
        LinkedHashMap<String, List<String>> form = new LinkedHashMap<>();
        form.put("name", List.of("Dean of students <b>"));
        form.put("description", List.of("Handles referrals"));
        form.put("reach", List.of("open_enrollments"));
        form.put("permissions", List.of("students.menu", "attendance.desk"));
        HttpResponse<String> created = postMulti("district-a.test", "/district/roles", DISTRICT_ADMIN, form);

        assertThat(created.statusCode()).isEqualTo(303);
        String location = created.headers().firstValue("Location").orElseThrow();
        assertThat(location).matches("/district/roles/\\d+/edit(\\?.*)?");
        long id = Long.parseLong(location.split("/")[3]);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.roles WHERE id = " + id + " AND built_in = 0 "
                + "AND assignable_by = N'district_admins' AND reach = N'open_enrollments'")).isEqualTo(1);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.role_permissions WHERE role_id = " + id)).isEqualTo(2);
        assertThat(count(DB_B, "SELECT COUNT(*) FROM dbo.roles WHERE built_in = 0")).as("other district").isZero();

        // The name is escaped wherever it is shown.
        String list = get("district-a.test", "/district/roles", DISTRICT_ADMIN).body();
        assertThat(list).contains("Dean of students &lt;b&gt;").doesNotContain("Dean of students <b>");
        assertThat(get("district-b.test", "/district/roles", DISTRICT_ADMIN).body()).doesNotContain("Dean of students");

        // Edit: add a permission, narrow the reach.
        String edit = get("district-a.test", location, DISTRICT_ADMIN).body();
        String version = hiddenValue(edit, "rowVersion");
        LinkedHashMap<String, List<String>> update = new LinkedHashMap<>();
        update.put("reach", List.of("caseload"));
        update.put("permissions", List.of("students.menu", "attendance.desk", "transcripts.view_caseload"));
        update.put("rowVersion", List.of(version));
        HttpResponse<String> saved = postMulti("district-a.test", "/district/roles/" + id + "/permissions", DISTRICT_ADMIN, update);
        assertThat(saved.statusCode()).isEqualTo(303);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.role_permissions WHERE role_id = " + id)).isEqualTo(3);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.roles WHERE id = " + id + " AND reach = N'caseload'")).isEqualTo(1);

        // Saving again with the version the page showed before the first save is refused, and changes nothing.
        HttpResponse<String> stale = postMulti("district-a.test", "/district/roles/" + id + "/permissions", DISTRICT_ADMIN, update);
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(stale.body()).contains("role=\"alert\"").contains("changed");
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.role_permissions WHERE role_id = " + id)).isEqualTo(3);
    }

    @Test
    void theDistrictAdminRoleKeepsItsLockedPermissions() throws Exception {
        long admin = count(DB_A, "SELECT id FROM dbo.roles WHERE role_key = N'district_admin'");
        String editBody = get("district-a.test", "/district/roles/" + admin + "/edit", DISTRICT_ADMIN).body();
        String version = hiddenValue(editBody, "rowVersion");
        LinkedHashMap<String, List<String>> form = new LinkedHashMap<>();
        form.put("reach", List.of("all_enrollments"));
        form.put("permissions", List.of("students.menu"));
        form.put("rowVersion", List.of(version));
        HttpResponse<String> response = postMulti("district-a.test", "/district/roles/" + admin + "/permissions", DISTRICT_ADMIN, form);

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("role=\"alert\"");
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.role_permissions WHERE role_id = " + admin
                + " AND permission_key = N'roles.edit'")).isEqualTo(1);
    }

    @Test
    void savingPermissionsWithoutRowVersionIsRefused() throws Exception {
        long registrar = count(DB_A, "SELECT id FROM dbo.roles WHERE role_key = N'registrar'");
        LinkedHashMap<String, List<String>> form = new LinkedHashMap<>();
        form.put("reach", List.of("open_enrollments"));
        form.put("permissions", List.of("students.menu"));
        HttpResponse<String> response = postMulti("district-a.test", "/district/roles/" + registrar + "/permissions", DISTRICT_ADMIN, form);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("role=\"alert\"").contains("version");
    }

    // ---- assigning roles ------------------------------------------------------------------------------

    @Test
    void aSchoolAdminAssignsARoleItFullyCoversAndTheAuditLogNamesThem() throws Exception {
        long registrar = count(DB_A, "SELECT id FROM dbo.roles WHERE role_key = N'registrar'");
        HttpResponse<String> response = post("district-a.test", "/district/role-assignments", SCHOOL_ADMIN, Map.of(
                "email", "new.hire@example.test", "roleId", Long.toString(registrar), "schoolId", "1"));

        assertThat(response.statusCode()).isEqualTo(303);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.user_role_assignments WHERE user_id = " + NEW_HIRE
                + " AND role_id = " + registrar + " AND school_id = 1 AND active = 1")).isEqualTo(1);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'user_role_assignments' "
                + "AND operation = 'INSERT' AND actor_user_id = " + SCHOOL_ADMIN)).isPositive();
        assertThat(get("district-a.test", "/district/roles/" + registrar + "/edit", DISTRICT_ADMIN).body())
                .contains("Nia Newhire");
    }

    @Test
    void aSchoolAdminAssignsBuiltInTeacherAtTheirSchool() throws Exception {
        long teacher = count(DB_A, "SELECT id FROM dbo.roles WHERE role_key = N'teacher'");
        HttpResponse<String> response = post("district-a.test", "/district/role-assignments", SCHOOL_ADMIN, Map.of(
                "email", "new.hire@example.test", "roleId", Long.toString(teacher), "schoolId", "1"));

        assertThat(response.statusCode()).isEqualTo(303);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.user_role_assignments WHERE user_id = " + NEW_HIRE
                + " AND role_id = " + teacher + " AND school_id = 1 AND active = 1")).isEqualTo(1);
    }

    @Test
    void aSchoolAdminAssigningACustomRoleWithPermissionsItLacksIsRefusedAndNothingIsWritten() throws Exception {
        // Create a custom role with sped.manage_iep (school_admins assignable); School admin lacks that permission.
        HttpResponse<String> created = post("district-a.test", "/district/roles", DISTRICT_ADMIN, Map.of(
                "name", "IEP Helper", "reach", "own_classes", "assignableBy", "school_admins"));
        assertThat(created.statusCode()).isEqualTo(303);
        long customId = count(DB_A, "SELECT id FROM dbo.roles WHERE role_key = N'iep_helper'");
        execute(DB_A, "UPDATE dbo.roles SET assignable_by = N'school_admins' WHERE id = " + customId);
        String version = hiddenValue(get("district-a.test", "/district/roles/" + customId + "/edit", DISTRICT_ADMIN).body(), "rowVersion");
        LinkedHashMap<String, List<String>> perms = new LinkedHashMap<>();
        perms.put("reach", List.of("own_classes"));
        perms.put("permissions", List.of("students.menu", "sped.manage_iep"));
        perms.put("rowVersion", List.of(version));
        assertThat(postMulti("district-a.test", "/district/roles/" + customId + "/permissions", DISTRICT_ADMIN, perms).statusCode()).isEqualTo(303);

        HttpResponse<String> response = post("district-a.test", "/district/role-assignments", SCHOOL_ADMIN, Map.of(
                "email", "outsider@example.test", "roleId", Long.toString(customId), "schoolId", "1"));

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("role=\"alert\"").contains("sped.manage_iep");
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.user_role_assignments WHERE user_id = " + OUTSIDER)).isZero();
    }

    @Test
    void aTeacherAssigningARoleGets403() throws Exception {
        long registrar = count(DB_A, "SELECT id FROM dbo.roles WHERE role_key = N'registrar'");
        HttpResponse<String> response = post("district-a.test", "/district/role-assignments", TEACHER, Map.of(
                "email", "outsider@example.test", "roleId", Long.toString(registrar), "schoolId", "1"));

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.user_role_assignments WHERE user_id = " + OUTSIDER)).isZero();
    }

    @Test
    void anUnknownEmailIsAClearErrorNotAServerFailure() throws Exception {
        long registrar = count(DB_A, "SELECT id FROM dbo.roles WHERE role_key = N'registrar'");
        HttpResponse<String> response = post("district-a.test", "/district/role-assignments", DISTRICT_ADMIN, Map.of(
                "email", "nobody@example.test", "roleId", Long.toString(registrar), "schoolId", "1"));

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("role=\"alert\"").contains("nobody@example.test");
    }

    // ---- ending an assignment -------------------------------------------------------------------------

    @Test
    void endingAnAssignmentNeedsSignInAndTheRightToManageStaff() throws Exception {
        long registrar = count(DB_A, "SELECT id FROM dbo.roles WHERE role_key = N'registrar'");
        execute(DB_A, "INSERT INTO dbo.users (email, display_name) VALUES (N'end.me@example.test', N'Ellis Ending')");
        long person = count(DB_A, "SELECT id FROM dbo.users WHERE email = N'end.me@example.test'");
        execute(DB_A, "INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) VALUES ("
                + person + ", " + registrar + ", 1)");
        long assignment = count(DB_A, "SELECT id FROM dbo.user_role_assignments WHERE user_id = " + person);
        String path = "/district/role-assignments/" + assignment + "/end";
        Map<String, String> form = Map.of("roleId", Long.toString(registrar));

        assertThat(post("district-a.test", path, null, form).statusCode()).isEqualTo(401);
        assertThat(post("district-a.test", path, TEACHER, form).statusCode()).isEqualTo(403);
        assertThat(count(DB_A, "SELECT active FROM dbo.user_role_assignments WHERE id = " + assignment)).isEqualTo(1);

        HttpResponse<String> ended = post("district-a.test", path, SCHOOL_ADMIN, form);

        assertThat(ended.statusCode()).isEqualTo(303);
        assertThat(count(DB_A, "SELECT CAST(active AS INT) FROM dbo.user_role_assignments WHERE id = " + assignment))
                .isZero();
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'user_role_assignments' "
                + "AND record_id = " + assignment + " AND operation = 'UPDATE' AND column_name = N'active' "
                + "AND actor_user_id = " + SCHOOL_ADMIN)).isEqualTo(1);
        // Ending it again finds nothing to end.
        assertThat(post("district-a.test", path, SCHOOL_ADMIN, form).statusCode()).isEqualTo(404);
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private HttpResponse<String> get(String host, String path, Long user) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", host);
        if (user != null) {
            request.header("X-Test-User", Long.toString(user));
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String host, String path, Long user, Map<String, String> form) throws Exception {
        LinkedHashMap<String, List<String>> multi = new LinkedHashMap<>();
        form.forEach((k, v) -> multi.put(k, List.of(v)));
        return postMulti(host, path, user, multi);
    }

    private HttpResponse<String> postMulti(String host, String path, Long user, Map<String, List<String>> form)
            throws Exception {
        List<String> pairs = new ArrayList<>();
        form.forEach((key, values) -> values.forEach(value -> pairs.add(
                URLEncoder.encode(key, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8))));
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", host)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(String.join("&", pairs)));
        if (user != null) {
            request.header("X-Test-User", Long.toString(user));
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> checkboxes(String html, String name) {
        Matcher m = Pattern.compile("<input[^>]*type=\"checkbox\"[^>]*name=\"" + name + "\"[^>]*>").matcher(html);
        List<String> out = new ArrayList<>();
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    private static List<String> checkedValues(String html, String name) {
        List<String> out = new ArrayList<>();
        for (String box : checkboxes(html, name)) {
            if (box.contains(" checked")) {
                Matcher v = Pattern.compile("value=\"([^\"]+)\"").matcher(box);
                if (v.find()) {
                    out.add(v.group(1));
                }
            }
        }
        return out;
    }

    private static String hiddenValue(String html, String name) {
        Matcher m = Pattern.compile("<input[^>]*type=\"hidden\"[^>]*name=\"" + name + "\"[^>]*value=\"([^\"]*)\"").matcher(html);
        assertThat(m.find()).as("hidden input " + name).isTrue();
        return m.group(1);
    }

    private static List<String> bannedWordsIn(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return BANNED_WORDS.stream().filter(w -> lower.contains(w.toLowerCase(Locale.ROOT))).toList();
    }

    private static long count(String database, String sql) throws SQLException {
        try (Connection connection = connect(database);
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection connection = connect(database); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Connection connect(String database) throws SQLException {
        return DriverManager.getConnection(jdbcUrl(database), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "District " + slug.substring(slug.length() - 1).toUpperCase(Locale.ROOT),
                Set.of(slug + ".test"), jdbcUrl(database), null, SQL_SERVER.getUsername(), SQL_SERVER.getPassword(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    /** Stands in for sign-in: the header becomes the request attribute the real sign-in sets. */
    static class TestSignInFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String user = request.getHeader("X-Test-User");
            if (user != null) {
                request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, Long.parseLong(user));
            }
            chain.doFilter(request, response);
        }
    }

    /** No default DataSource: each district's database comes from the TenantPoolManager. */
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({RolesController.class, RoleService.class, RoleRepository.class})
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(16, 4);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(district("district-a", DB_A), district("district-b", DB_B));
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

        @Bean
        TestSignInFilter testSignInFilter() {
            return new TestSignInFilter();
        }
    }
}
