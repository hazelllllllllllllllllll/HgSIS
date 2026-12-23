package org.hydrogen.web.rostering;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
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
import org.hydrogen.domain.rostering.CleverExportService;
import org.hydrogen.domain.rostering.OneRosterExportService;
import org.hydrogen.domain.rostering.OneRosterGradebookService;
import org.hydrogen.domain.rostering.OneRosterOAuthService;
import org.hydrogen.domain.rostering.RosteringModels.CreatedClientResult;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Full live SQL Server HTTP test suite for Wave 1 Track 1A:
 * <ol>
 *   <li>OAuth2 {@code client_credentials} client creation, secret exchange ({@code 200}), and invalid secret ({@code 401});</li>
 *   <li>OneRoster {@code v1p1} and {@code v1p2} REST reads across all 10 collections (verifying {@code role} in 1.1
 *       and {@code roles} array in 1.2), FERPA headers, {@code X-Total-Count}, and {@code dbo.access_log_entries};</li>
 *   <li>Writable OneRoster gradebook ({@code PUT /lineItems/{sourcedId}} &amp; {@code PUT /results/{sourcedId}}),
 *       locked grading period rejection ({@code 422}), and read-only scope refusal ({@code 403});</li>
 *   <li>OneRoster 1.1 ZIP, OneRoster 1.2 ZIP, and Clever 5-file + {@code contacts.csv} ZIP downloads with
 *       formula-safe RFC-4180 CSVs, exclusion of ended / {@code no_contact} guardians, and
 *       {@code dbo.rostering_export_runs} logging;</li>
 *   <li>{@code /integrations/rostering} strict UI contract, RBAC ({@code 403} for teacher), and
 *       {@link AccessLogRouteSweep} verification.</li>
 * </ol>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = OneRosterAndCleverWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class OneRosterAndCleverWebTest {

    private static final String HOST = "roster-w.test";
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;

    private static long districtAdmin;
    private static long itTech;
    private static long teacherUser;
    private static long schoolId;
    private static long schoolYearId;
    private static long openGpId;
    private static long lockedGpId;
    private static long sectionId;
    private static long lockedSectionId;
    private static long studentId;
    private static long formulaStudentId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    OneRosterOAuthService oauthService;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("rostering_web");
        tenant = new TenantDescriptor(
                "roster-w",
                "Lakeview Public Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(6);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'roster-w', N'Lakeview Public Schools')");
        schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Lakeview High', N'04401')");
        schoolYearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termOpenId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, school_id, name, code, term_kind, starts_on, ends_on, is_current) "
                + "VALUES (" + schoolYearId + ", " + schoolId + ", N'Semester 1', N'S1', N'semester', '2026-08-25', '2027-01-15', 1)");
        long termLockedId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, school_id, name, code, term_kind, starts_on, ends_on, is_current) "
                + "VALUES (" + schoolYearId + ", " + schoolId + ", N'Semester 2', N'S2', N'semester', '2027-01-16', '2027-06-15', 0)");

        openGpId = insert(jdbc, "INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on, status) "
                + "VALUES (" + schoolYearId + ", " + schoolId + ", " + termOpenId + ", N'Q1', N'Quarter 1', '2026-08-25', '2026-11-01', N'open')");
        lockedGpId = insert(jdbc, "INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on, status) "
                + "VALUES (" + schoolYearId + ", " + schoolId + ", " + termLockedId + ", N'Q3', N'Quarter 3', '2027-01-16', '2027-03-31', N'locked')");

        districtAdmin = userWithRole(jdbc, "dadmin@roster-w.test", "Jordan Admin", "district_admin", null);
        itTech = userWithRole(jdbc, "tech@roster-w.test", "Taylor Tech", "it_technician", null);
        teacherUser = userWithRole(jdbc, "teacher@roster-w.test", "Morgan Rivera", "teacher", schoolId);

        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title, department) "
                + "VALUES (" + districtId + ", " + schoolId + ", N'BIO101', N'Biology I', N'Science')");
        sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                + "VALUES (" + schoolYearId + ", " + termOpenId + ", " + schoolId + ", " + courseId + ", N'01', N'B12', 1)");
        lockedSectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                + "VALUES (" + schoolYearId + ", " + termLockedId + ", " + schoolId + ", " + courseId + ", N'02', N'B14', 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherUser).update();

        studentId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, grade_level, birth_date, gender, status) "
                + "VALUES (" + schoolId + ", N'STU-1001', N'9001001001', N'Avery', N'Chen', N'10', '2011-04-12', N'female', N'active')");
        formulaStudentId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'STU-1002', N'=CMD()', N'FormulaTest', N'10', N'active')");

        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, grade_level, is_primary, status) "
                + "VALUES (?, ?, ?, '2026-08-25', N'10', 1, N'active')")
                .params(studentId, schoolId, schoolYearId).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentId, sectionId).update();

        // Guardians: 1 valid active guardian, 1 ended guardian, 1 no_contact guardian
        long okGuardian = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile) "
                + "VALUES (N'Elena', N'Chen', N'elena.chen@family.test', N'555-0100')");
        long endedGuardian = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile) "
                + "VALUES (N'Ended', N'Contact', N'ended@family.test', N'555-0199')");
        long noContactGuardian = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile) "
                + "VALUES (N'Restricted', N'NoContact', N'blocked@family.test', N'555-0188')");

        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, flags_json) "
                + "VALUES (?, ?, N'Mother', N'[\"pickup_allowed\"]')")
                .params(studentId, okGuardian).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, flags_json, ended_at, ended_reason) "
                + "VALUES (?, ?, N'Former', N'[]', SYSUTCDATETIME(), N'Court order')")
                .params(studentId, endedGuardian).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, flags_json) "
                + "VALUES (?, ?, N'Father', N'[\"no_contact\"]')")
                .params(studentId, noContactGuardian).update();

        long catId = insert(jdbc, "INSERT INTO dbo.assignment_categories (section_id, name, weight_percent, active) "
                + "VALUES (" + sectionId + ", N'Labs', 40.000, 1)");
        long seedAssignmentId = insert(jdbc, "INSERT INTO dbo.assignments (section_id, grading_period_id, category_id, title, points_possible, published, active) "
                + "VALUES (" + sectionId + ", " + openGpId + ", " + catId + ", N'Lab 1: Cell Microscopy', 50.00, 1, 1)");
        jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code, comment, recorded_by_user_id) "
                + "VALUES (?, ?, 47.50, N'scored', N'Strong lab notes', ?)")
                .params(seedAssignmentId, studentId, teacherUser).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void routeSweepAndRosteringConsoleRbacAndUiContract() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        // Unauthorized teacher gets 403; admin and it_technician get 200.
        assertThat(getAsUser(teacherUser, "/integrations/rostering").statusCode()).isEqualTo(403);
        assertThat(getAsUser(itTech, "/integrations/rostering").statusCode()).isEqualTo(200);

        HttpResponse<String> console = getAsUser(districtAdmin, "/integrations/rostering");
        assertThat(console.statusCode()).isEqualTo(200);
        assertThat(console.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(console.body())
                .contains("OneRoster + Clever rostering")
                .contains("Create OAuth2 API client")
                .contains("/integrations/rostering/export/oneroster-1-1")
                .contains("/integrations/rostering/export/oneroster-1-2")
                .contains("/integrations/rostering/export/clever");
        assertStrictUiContract(console.body());
    }

    @Test
    void oauthTokenExchangeOneRosterV1p1AndV1p2ReadsAndAuditLogging() throws Exception {
        // 1. Unauthenticated request gets 401 with strict headers.
        HttpResponse<String> unauth = getOneRoster("/ims/oneroster/v1p2/orgs", null);
        assertThat(unauth.statusCode()).isEqualTo(401);
        assertThat(unauth.headers().firstValue("X-FERPA-Redisclosure-Prohibited")).contains("true");
        assertThat(unauth.headers().firstValue("Cache-Control")).contains("private, no-store");

        // 2. Create full-scope client via service & test token exchange (good secret = 200, bad secret = 401).
        CreatedClientResult created = oauthService.createClient(
                ds, districtAdmin, "Full Roster + Gradebook Sync", "both",
                List.of("roster.readonly", "demographics.readonly", "gradebook.readonly", "gradebook.createput"),
                List.of());

        HttpResponse<String> badSecret = postTokenForm(
                created.client().clientId(), "wrong-secret-value", null);
        assertThat(badSecret.statusCode()).isEqualTo(401);

        HttpResponse<String> tokenResp = postTokenBasic(
                created.client().clientId(), created.plaintextSecret(), null);
        assertThat(tokenResp.statusCode()).isEqualTo(200);
        JsonNode tokenJson = JSON.readTree(tokenResp.body());
        String bearer = tokenJson.get("access_token").asString();
        assertThat(bearer).isNotBlank();
        assertThat(tokenJson.get("token_type").asString()).isEqualTo("Bearer");
        assertThat(tokenJson.get("expires_in").asLong()).isEqualTo(3600L);

        // 3. Query all collections across v1p1 and v1p2.
        for (String collection : List.of(
                "orgs", "academicSessions", "courses", "classes", "users",
                "enrollments", "demographics", "categories", "lineItems", "results")) {
            HttpResponse<String> v11 = getOneRoster("/ims/oneroster/v1p1/" + collection, bearer);
            assertThat(v11.statusCode()).as("v1p1 " + collection).isEqualTo(200);
            assertThat(v11.headers().firstValue("X-FERPA-Redisclosure-Prohibited")).contains("true");
            assertThat(v11.headers().firstValue("Cache-Control")).contains("private, no-store");
            assertThat(v11.headers().firstValue("X-Total-Count")).isPresent();

            HttpResponse<String> v12 = getOneRoster("/ims/oneroster/v1p2/" + collection, bearer);
            assertThat(v12.statusCode()).as("v1p2 " + collection).isEqualTo(200);
            assertThat(v12.headers().firstValue("X-FERPA-Redisclosure-Prohibited")).contains("true");
            assertThat(v12.headers().firstValue("Cache-Control")).contains("private, no-store");
            assertThat(v12.headers().firstValue("X-Total-Count")).isPresent();
        }

        // 4. Verify OneRoster 1.1 users carry singular "role" and 1.2 users carry "roles" array.
        JsonNode users11 = JSON.readTree(getOneRoster("/ims/oneroster/v1p1/users", bearer).body()).get("users");
        assertThat(users11.isArray()).isTrue();
        assertThat(users11.size()).isGreaterThan(0);
        assertThat(users11.get(0).has("role")).isTrue();
        assertThat(users11.get(0).has("roles")).isFalse();

        JsonNode users12 = JSON.readTree(getOneRoster("/ims/oneroster/v1p2/users", bearer).body()).get("users");
        assertThat(users12.isArray()).isTrue();
        assertThat(users12.size()).isGreaterThan(0);
        assertThat(users12.get(0).has("roles")).isTrue();
        assertThat(users12.get(0).get("roles").isArray()).isTrue();
        assertThat(users12.get(0).has("role")).isFalse();

        // 5. Verify FERPA access log recorded student-bearing OneRoster reads.
        JdbcClient jdbc = JdbcClient.create(ds);
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            Integer usersLogged = jdbc.sql("""
                            SELECT COUNT(*) FROM dbo.access_log_entries
                            WHERE path = N'/ims/oneroster/v1p2/users'
                              AND action = N'oneroster_roster_read'
                              AND http_status = 200
                            """).query(Integer.class).single();
            assertThat(usersLogged).isGreaterThanOrEqualTo(1);
            Integer demoLogged = jdbc.sql("""
                            SELECT COUNT(*) FROM dbo.access_log_entries
                            WHERE path = N'/ims/oneroster/v1p2/demographics'
                              AND action = N'oneroster_demographics_read'
                              AND http_status = 200
                            """).query(Integer.class).single();
            assertThat(demoLogged).isGreaterThanOrEqualTo(1);
        });
    }

    @Test
    void writableGradebookPutLineItemsAndResultsEnforcesScopeAndLockedPeriods() throws Exception {
        // Read-only client (no gradebook.createput)
        CreatedClientResult readOnlyClient = oauthService.createClient(
                ds, districtAdmin, "ReadOnly LMS", "both",
                List.of("roster.readonly", "gradebook.readonly"), List.of());
        String readOnlyToken = JSON.readTree(
                postTokenForm(readOnlyClient.client().clientId(), readOnlyClient.plaintextSecret(), null).body())
                .get("access_token").asString();

        // Writable gradebook client
        CreatedClientResult writeClient = oauthService.createClient(
                ds, districtAdmin, "Writable LMS", "both",
                List.of("roster.readonly", "gradebook.readonly", "gradebook.createput"), List.of());
        String writeToken = JSON.readTree(
                postTokenForm(writeClient.client().clientId(), writeClient.plaintextSecret(), null).body())
                .get("access_token").asString();

        String lineItemJson = """
                {
                  "lineItem": {
                    "title": "Chapter 3 Mitosis Quiz",
                    "description": "Synced from external LMS",
                    "class": { "sourcedId": "section-%d", "type": "class" },
                    "dueDate": "2026-10-15",
                    "resultValueMin": 0,
                    "resultValueMax": 50
                  }
                }
                """.formatted(sectionId);

        // 1. Read-only token gets 403 on PUT lineItems.
        HttpResponse<String> roPut = putOneRoster("/ims/oneroster/v1p2/lineItems/ext-li-1", readOnlyToken, lineItemJson);
        assertThat(roPut.statusCode()).isEqualTo(403);

        // 2. Writable token creates assignment + oneroster_line_item_links (201).
        HttpResponse<String> putLi = putOneRoster("/ims/oneroster/v1p2/lineItems/ext-li-1", writeToken, lineItemJson);
        assertThat(putLi.statusCode()).isEqualTo(201);
        assertThat(putLi.body()).contains("ext-li-1").contains("Chapter 3 Mitosis Quiz");

        JdbcClient jdbc = JdbcClient.create(ds);
        Long linkedAssignmentId = jdbc.sql(
                        "SELECT assignment_id FROM dbo.oneroster_line_item_links WHERE sourced_id = N'ext-li-1'")
                .query(Long.class).single();
        assertThat(linkedAssignmentId).isPositive();

        // 3. PUT result writes dbo.gradebook_scores (201).
        String resultJson = """
                {
                  "result": {
                    "lineItem": { "sourcedId": "ext-li-1", "type": "lineItem" },
                    "student": { "sourcedId": "student-%d", "type": "user" },
                    "scoreStatus": "fully graded",
                    "score": 46.50,
                    "comment": "Well done"
                  }
                }
                """.formatted(studentId);
        HttpResponse<String> putRes = putOneRoster("/ims/oneroster/v1p2/results/ext-res-1", writeToken, resultJson);
        assertThat(putRes.statusCode()).isEqualTo(201);

        BigDecimal storedScore = jdbc.sql(
                        "SELECT raw_score FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id = ?")
                .params(linkedAssignmentId, studentId)
                .query(BigDecimal.class).single();
        assertThat(storedScore).isEqualByComparingTo("46.50");

        // 4. Locked grading period returns 422.
        String lockedLineItemJson = """
                {
                  "lineItem": {
                    "title": "Blocked Locked Period Quiz",
                    "class": { "sourcedId": "section-%d", "type": "class" },
                    "gradingPeriod": { "sourcedId": "gp-%d", "type": "academicSession" },
                    "resultValueMin": 0,
                    "resultValueMax": 100
                  }
                }
                """.formatted(lockedSectionId, lockedGpId);
        HttpResponse<String> lockedResp = putOneRoster(
                "/ims/oneroster/v1p2/lineItems/ext-li-locked", writeToken, lockedLineItemJson);
        assertThat(lockedResp.statusCode()).isEqualTo(422);
        assertThat(lockedResp.body()).contains("locked");
    }

    @Test
    void oneRosterAndCleverZipExportsAreFormulaSafeExcludeRestrictedContactsAndLogAuditRuns() throws Exception {
        // 1. OneRoster 1.1 ZIP
        HttpResponse<byte[]> zip11 = postBytesAsUser(districtAdmin, "/integrations/rostering/export/oneroster-1-1");
        assertThat(zip11.statusCode()).isEqualTo(200);
        assertThat(zip11.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).contains("application/zip"));
        assertThat(zip11.headers().firstValue("X-FERPA-Redisclosure-Prohibited")).contains("true");
        assertThat(zip11.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(zip11.headers().firstValue("X-Content-Type-Options")).contains("nosniff");

        Map<String, String> files11 = unzip(zip11.body());
        assertThat(files11.keySet()).containsExactlyInAnyOrder(
                "manifest.csv", "orgs.csv", "academicSessions.csv", "courses.csv",
                "classes.csv", "users.csv", "enrollments.csv", "demographics.csv");
        assertThat(files11.get("manifest.csv")).contains("oneroster.version,1.1");
        assertThat(files11.get("users.csv")).contains("'=CMD()").contains("Avery");

        // 2. OneRoster 1.2 ZIP (includes roles.csv)
        HttpResponse<byte[]> zip12 = postBytesAsUser(districtAdmin, "/integrations/rostering/export/oneroster-1-2");
        assertThat(zip12.statusCode()).isEqualTo(200);
        Map<String, String> files12 = unzip(zip12.body());
        assertThat(files12.keySet()).containsExactlyInAnyOrder(
                "manifest.csv", "orgs.csv", "academicSessions.csv", "courses.csv",
                "classes.csv", "users.csv", "roles.csv", "enrollments.csv", "demographics.csv");
        assertThat(files12.get("manifest.csv")).contains("oneroster.version,1.2").contains("file.roles,bulk");
        assertThat(files12.get("roles.csv")).contains("userSourcedId,roleType,role");

        // 3. Clever 5-file + contacts.csv ZIP
        HttpResponse<byte[]> zipClever = postBytesAsUser(districtAdmin, "/integrations/rostering/export/clever");
        assertThat(zipClever.statusCode()).isEqualTo(200);
        Map<String, String> filesClever = unzip(zipClever.body());
        assertThat(filesClever.keySet()).containsExactlyInAnyOrder(
                "schools.csv", "students.csv", "teachers.csv", "sections.csv", "enrollments.csv", "contacts.csv");
        assertThat(filesClever.get("students.csv")).contains("'=CMD()").contains("STU-1001");
        assertThat(filesClever.get("contacts.csv"))
                .contains("Elena Chen")
                .doesNotContain("ended@family.test")
                .doesNotContain("blocked@family.test")
                .doesNotContain("Restricted NoContact");

        // 4. All 3 export runs logged in dbo.rostering_export_runs
        JdbcClient jdbc = JdbcClient.create(ds);
        List<String> loggedFormats = jdbc.sql(
                        "SELECT export_format FROM dbo.rostering_export_runs ORDER BY id ASC")
                .query(String.class).list();
        assertThat(loggedFormats).contains("oneroster_1_1_csv", "oneroster_1_2_csv", "clever_5_file");
    }

    // ---- HTTP & Verification Helpers --------------------------------------------------------------------

    private HttpResponse<String> getAsUser(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> postBytesAsUser(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User", Long.toString(actorUserId))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postTokenForm(String clientId, String clientSecret, String scope) throws Exception {
        StringBuilder form = new StringBuilder("grant_type=client_credentials")
                .append("&client_id=").append(enc(clientId))
                .append("&client_secret=").append(enc(clientSecret));
        if (scope != null && !scope.isBlank()) {
            form.append("&scope=").append(enc(scope));
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ims/oneroster/oauth/token"))
                .header("X-Forwarded-Host", HOST)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form.toString()))
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postTokenBasic(String clientId, String clientSecret, String scope) throws Exception {
        String basic = Base64.getEncoder().encodeToString(
                (clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        String body = "grant_type=client_credentials"
                + (scope != null && !scope.isBlank() ? "&scope=" + enc(scope) : "");
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ims/oneroster/oauth/token"))
                .header("X-Forwarded-Host", HOST)
                .header("Authorization", "Basic " + basic)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getOneRoster(String path, String bearerToken) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Accept", "application/json")
                .GET();
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> putOneRoster(String path, String bearerToken, String jsonBody) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Authorization", "Bearer " + bearerToken)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, String> unzip(byte[] zipBytes) throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                files.put(entry.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
                zis.closeEntry();
            }
        }
        return files;
    }

    private static void assertStrictUiContract(String html) {
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(html).doesNotContain("style=\"");
        assertThat(html).doesNotContain("app-button--raised").doesNotContain("app-button--outlined");
        assertThat(html).doesNotContain("#007278").doesNotContain("#077568").doesNotContain("--ui-teal");
        assertThat(html).doesNotContain("<svg");
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("HTML must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static long userWithRole(JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key COLLATE DATABASE_DEFAULT = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    @EnableAutoConfiguration(excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"
    })
    @Import({
        OneRosterOAuthService.class,
        OneRosterExportService.class,
        OneRosterGradebookService.class,
        CleverExportService.class,
        OneRosterSecurityConfig.class,
        OneRosterApiController.class,
        RosteringAdminController.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class,
        PrivacyBlurFilter.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String h) {
                    return HOST.equals(h) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String s) {
                    return "roster-w".equals(s) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(tenant);
                }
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
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean
        @Order(10)
        SecurityFilterChain testAdminSecurityFilterChain(HttpSecurity http) throws Exception {
            OncePerRequestFilter testActorFilter = new OncePerRequestFilter() {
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
                                uid, "roster-w", "u" + uid + "@roster-w.test", "User " + uid,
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

            return http
                    .securityMatcher("/integrations/**")
                    .csrf(c -> c.disable())
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .addFilterBefore(testActorFilter, AnonymousAuthenticationFilter.class)
                    .build();
        }
    }
}
