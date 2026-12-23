package org.hydrogen.web.portals;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.olr.AnnualDataConfirmationService;
import org.hydrogen.domain.olr.PublicOlrService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Live SQL Server + Spring Security + JTE integration tests for Wave 2 T1-02 Track 2C:
 * <ul>
 *   <li>Returning-family Annual Data Confirmation ({@code GET /portal/confirm},
 *       {@code POST /portal/confirm/{studentId}}) without address change sets {@code status = 'confirmed'},
 *       saves typed e-signature, and unlocks a gated schedule;</li>
 *   <li>Submitting with an address change routes to {@code status = 'residency_review'} without
 *       overwriting the verified {@code dbo.households} address;</li>
 *   <li>When {@code gateScheduleUntilConfirmed = true}, unconfirmed students see the confirmation gate
 *       prompt instead of their class schedule, and see their schedule once confirmed;</li>
 *   <li>Unlinked users and cross-family guardians receive {@code 403}; {@link AccessLogRouteSweep} and
 *       strict UI / CSP / copy hygiene pass.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = PortalDataConfirmationWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class PortalDataConfirmationWebTest {

    private static final String HOST = "confirm-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;

    private static long studentOneId;
    private static long studentTwoId;
    private static long otherStudentId;
    private static long familyHouseholdId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("t102_confirm_web");
        dbOps = SharedSqlServer.createDatabase("t102_confirm_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        DriverManagerDataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);

        long distId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'confirm-web', N'Huron Valley Schools')");
        long schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Huron High')");
        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long periodId = insert(jdbc, "INSERT INTO dbo.grading_periods (school_year_id, code, name, starts_on, ends_on) "
                + "VALUES (" + yearId + ", N'Q1', N'Quarter 1', '2026-08-25', '2026-11-01')");
        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                + "VALUES (" + distId + ", " + schoolId + ", N'BIO201', N'Honors Biology')");
        long sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) "
                + "VALUES (" + yearId + ", " + schoolId + ", " + courseId + ", N'01', 1)");

        long staffUserId = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'registrar@confirm-web.test', N'Sam Registrar')");
        long parentUserId = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'parent@confirm-web.test', N'Elena Guardian')");
        long otherParentUserId = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'other-parent@confirm-web.test', N'Marcus Neighbor')");
        insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'unlinked@confirm-web.test', N'Unlinked Visitor')");

        long parentGuardianId = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) "
                + "VALUES (" + parentUserId + ", N'Elena', N'Guardian', N'parent@confirm-web.test', N'734-555-0111')");
        long otherGuardianId = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) "
                + "VALUES (" + otherParentUserId + ", N'Marcus', N'Neighbor', N'other-parent@confirm-web.test', N'734-555-0222')");

        studentOneId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolId + ", N'HV-1001', N'Maya', N'Guardian', N'10', '2011-03-15', N'active')");
        studentTwoId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolId + ", N'HV-1002', N'Leo', N'Guardian', N'08', '2013-07-22', N'active')");
        otherStudentId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolId + ", N'HV-2001', N'Owen', N'Neighbor', N'09', '2012-05-10', N'active')");

        for (long sid : new long[] {studentOneId, studentTwoId, otherStudentId}) {
            jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status) "
                    + "VALUES (?, ?, ?, N'10', '2026-08-25', 1, N'home', 1.00, N'active')")
                    .params(sid, schoolId, yearId).update();
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, sectionId).update();
        }

        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) VALUES "
                + "(?, ?, N'Mother', 1, 1), (?, ?, N'Mother', 1, 1), (?, ?, N'Father', 1, 1)")
                .params(studentOneId, parentGuardianId, studentTwoId, parentGuardianId, otherStudentId, otherGuardianId)
                .update();

        familyHouseholdId = insert(jdbc, "INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'425 Maple Grove Dr', N'Ann Arbor', N'MI', N'48104')");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?), (?, ?)")
                .params(familyHouseholdId, studentOneId, familyHouseholdId, studentTwoId).update();
        jdbc.sql("INSERT INTO dbo.household_members (household_id, guardian_id) VALUES (?, ?)")
                .params(familyHouseholdId, parentGuardianId).update();

        long catId = insert(jdbc, "INSERT INTO dbo.assignment_categories (section_id, name, weight_percent) "
                + "VALUES (" + sectionId + ", N'Labs', 100.000)");
        long labId = insert(jdbc, "INSERT INTO dbo.assignments (section_id, grading_period_id, category_id, title, points_possible, published) "
                + "VALUES (" + sectionId + ", " + periodId + ", " + catId + ", N'Microscopy Lab', 100.00, 1)");
        for (long sid : new long[] {studentOneId, studentTwoId}) {
            jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, 95.00, N'scored')")
                    .params(labId, sid).update();
        }

        new PublicOlrService().saveCampaign(
                ds,
                staffUserId,
                false,
                List.of(),
                "Welcome back! Please review your family details before classes begin.",
                true,
                true);
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void accessLogRouteSweepAndStrictUiHygienePass() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        for (String rel : List.of(
                "src/main/jte/portals/confirm.jte",
                "src/main/jte/portals/index.jte",
                "src/main/jte/portals/student.jte",
                "src/main/jte/portals/academics.jte")) {
            String src = Files.readString(Path.of(rel));
            assertNoBannedWords(rel, src);
            assertThat(src).as(rel + " zero inline svg").doesNotContain("<svg");
            assertThat(src.toLowerCase(Locale.ROOT)).as(rel + " zero teal")
                    .doesNotContain("--ui-teal")
                    .doesNotContain("#007278")
                    .doesNotContain("#077568")
                    .doesNotContain("teal");
            assertThat(src).as(rel + " zero forbidden button classes")
                    .doesNotContain("app-button--raised")
                    .doesNotContain("app-button--outlined");
            assertThat(INLINE_STYLE_ATTR.matcher(src).find()).as(rel + " zero inline style").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(src).find()).as(rel + " zero inline event").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(src).find()).as(rel + " zero inline script").isFalse();
        }
    }

    @Test
    void guardianConfirmsWithoutAddressChangeUnlocksGatedScheduleAndSavesSignature() throws Exception {
        Browser parent = new Browser("198.51.100.31");
        parent.signInWithOtp("parent@confirm-web.test");

        // 1) Portal home shows calm prominent banner linking to /portal/confirm
        HttpResponse<String> home = parent.get("/portal");
        assertThat(home.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(home);
        assertRenderedPortalHygiene("GET /portal", home.body());
        assertThat(home.body())
                .contains("Annual data confirmation is open")
                .contains("href=\"/portal/confirm\"");

        // 2) While unconfirmed and gateScheduleUntilConfirmed = true, schedule is replaced by confirmation prompt
        HttpResponse<String> gatedOverview = parent.get("/portal/students/" + studentOneId);
        assertThat(gatedOverview.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(gatedOverview);
        assertRenderedPortalHygiene("GET /portal/students/{id} (gated)", gatedOverview.body());
        assertThat(gatedOverview.body())
                .contains("Complete your annual data confirmation to view this year's schedule")
                .contains("href=\"/portal/confirm?studentId=" + studentOneId + "\"")
                .doesNotContain("Honors Biology")
                .doesNotContain("BIO201");

        HttpResponse<String> gatedAcademics = parent.get("/portal/students/" + studentOneId + "/academics");
        assertThat(gatedAcademics.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(gatedAcademics);
        assertRenderedPortalHygiene("GET /portal/students/{id}/academics (gated)", gatedAcademics.body());
        assertThat(gatedAcademics.body())
                .contains("Complete your annual data confirmation to view this year's schedule")
                .doesNotContain("Honors Biology")
                .doesNotContain("BIO201");

        // 3) GET /portal/confirm renders per-child cards & prefilled 4-step form
        HttpResponse<String> confirmPage = parent.get("/portal/confirm?studentId=" + studentOneId);
        assertThat(confirmPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(confirmPage);
        assertRenderedPortalHygiene("GET /portal/confirm", confirmPage.body());
        Matcher title = Pattern.compile("<title>([^<]*)</title>").matcher(confirmPage.body());
        assertThat(title.find()).isTrue();
        assertThat(title.group(1)).doesNotContain("Maya").doesNotContain("Guardian");
        assertThat(confirmPage.body())
                .contains("Needs confirmation")
                .contains("425 Maple Grove Dr")
                .contains("Ann Arbor")
                .contains("48104")
                .contains("parent@confirm-web.test");

        // 4) Missing CSRF returns 403
        HttpResponse<String> missingCsrf = parent.post("/portal/confirm/" + studentOneId, Map.of(
                "streetLine1", "425 Maple Grove Dr",
                "city", "Ann Arbor",
                "stateCode", "MI",
                "postalCode", "48104",
                "handbookAcknowledged", "true",
                "eSignedName", "Elena Guardian"));
        assertThat(missingCsrf.statusCode()).isEqualTo(403);

        // 5) Missing handbook acknowledgment redirects with validation error and does not confirm
        String csrf = extractCsrf(confirmPage.body());
        HttpResponse<String> missingHandbook = parent.post("/portal/confirm/" + studentOneId, Map.of(
                "_csrf", csrf,
                "streetLine1", "425 Maple Grove Dr",
                "city", "Ann Arbor",
                "stateCode", "MI",
                "postalCode", "48104",
                "eSignedName", "Elena Guardian"));
        assertThat(missingHandbook.statusCode()).isEqualTo(303);
        assertThat(missingHandbook.headers().firstValue("Location").orElse("")).contains("error=");

        // 6) Valid submission WITHOUT address change -> status = 'confirmed', e-signature saved, schedule unlocked
        HttpResponse<String> refreshed = parent.get("/portal/confirm?studentId=" + studentOneId);
        String validCsrf = extractCsrf(refreshed.body());
        Map<String, String> validForm = new LinkedHashMap<>();
        validForm.put("_csrf", validCsrf);
        validForm.put("preferredFirstName", "Maya");
        validForm.put("homeLanguage", "English");
        validForm.put("streetLine1", "425 Maple Grove Dr");
        validForm.put("city", "Ann Arbor");
        validForm.put("stateCode", "MI");
        validForm.put("postalCode", "48104");
        validForm.put("guardianPhoneMobile", "734-555-0111");
        validForm.put("guardianEmail", "parent@confirm-web.test");
        validForm.put("emergencyContactName", "Jordan Rivera");
        validForm.put("emergencyContactPhone", "734-555-0199");
        validForm.put("handbookAcknowledged", "true");
        validForm.put("eSignedName", "Elena Guardian");

        HttpResponse<String> submitResp = parent.post("/portal/confirm/" + studentOneId, validForm);
        assertThat(submitResp.statusCode()).isEqualTo(303);
        assertNoStoreHeaders(submitResp);
        String redirectLocation = submitResp.headers().firstValue("Location").orElse("");
        assertThat(redirectLocation).startsWith("/portal/confirm?notice=");

        HttpResponse<String> afterConfirm = parent.get(redirectLocation);
        assertThat(afterConfirm.statusCode()).isEqualTo(200);
        assertRenderedPortalHygiene("GET /portal/confirm (after confirm)", afterConfirm.body());
        assertThat(afterConfirm.body())
                .contains("Confirmed")
                .contains("Elena Guardian");

        ConfirmationRow dbRow = loadConfirmationRow(studentOneId);
        assertThat(dbRow).isNotNull();
        assertThat(dbRow.status()).isEqualTo("confirmed");
        assertThat(dbRow.addressChanged()).isFalse();
        assertThat(dbRow.eSignedName()).isEqualTo("Elena Guardian");
        assertThat(dbRow.eSignedAtNotNull()).isTrue();

        // 7) Schedule is now unlocked on both Overview and Academics!
        HttpResponse<String> unlockedOverview = parent.get("/portal/students/" + studentOneId);
        assertThat(unlockedOverview.statusCode()).isEqualTo(200);
        assertThat(unlockedOverview.body())
                .contains("Honors Biology")
                .contains("BIO201")
                .doesNotContain("Complete your annual data confirmation to view this year's schedule");

        HttpResponse<String> unlockedAcademics = parent.get("/portal/students/" + studentOneId + "/academics");
        assertThat(unlockedAcademics.statusCode()).isEqualTo(200);
        assertThat(unlockedAcademics.body())
                .contains("Honors Biology")
                .doesNotContain("Complete your annual data confirmation to view this year's schedule");

        // 8) FERPA access log captured view and submit actions
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(queryLong("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'portal_annual_confirmation_view'"))
                    .isGreaterThanOrEqualTo(1L);
            assertThat(queryLong("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'portal_annual_confirmation_submit'"))
                    .isGreaterThanOrEqualTo(1L);
        });
    }

    @Test
    void guardianConfirmsWithAddressChangeRoutesToResidencyReviewWithoutOverwritingHousehold() throws Exception {
        Browser parent = new Browser("198.51.100.32");
        parent.signInWithOtp("parent@confirm-web.test");

        HttpResponse<String> confirmPage = parent.get("/portal/confirm?studentId=" + studentTwoId);
        assertThat(confirmPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(confirmPage.body());

        Map<String, String> movedForm = new LinkedHashMap<>();
        movedForm.put("_csrf", csrf);
        movedForm.put("preferredFirstName", "Leo");
        movedForm.put("homeLanguage", "Spanish");
        movedForm.put("streetLine1", "999 Cedar Lane");
        movedForm.put("city", "Ypsilanti");
        movedForm.put("stateCode", "MI");
        movedForm.put("postalCode", "48197");
        movedForm.put("guardianPhoneMobile", "734-555-0111");
        movedForm.put("guardianEmail", "parent@confirm-web.test");
        movedForm.put("emergencyContactName", "Jordan Rivera");
        movedForm.put("emergencyContactPhone", "734-555-0199");
        movedForm.put("directoryOptOut", "true");
        movedForm.put("handbookAcknowledged", "true");
        movedForm.put("eSignedName", "Elena Guardian");

        HttpResponse<String> submitResp = parent.post("/portal/confirm/" + studentTwoId, movedForm);
        assertThat(submitResp.statusCode()).isEqualTo(303);
        String location = submitResp.headers().firstValue("Location").orElse("");
        assertThat(location).startsWith("/portal/confirm?notice=");

        HttpResponse<String> afterSubmit = parent.get(location);
        assertThat(afterSubmit.statusCode()).isEqualTo(200);
        assertRenderedPortalHygiene("GET /portal/confirm (residency review)", afterSubmit.body());
        assertThat(afterSubmit.body())
                .contains("Residency review")
                .contains("residency proof review");

        ConfirmationRow dbRow = loadConfirmationRow(studentTwoId);
        assertThat(dbRow).isNotNull();
        assertThat(dbRow.status()).isEqualTo("residency_review");
        assertThat(dbRow.addressChanged()).isTrue();
        assertThat(dbRow.proposedAddressJson()).contains("999 Cedar Lane").contains("Ypsilanti");
        assertThat(dbRow.eSignedName()).isEqualTo("Elena Guardian");

        // Original verified household address MUST NOT be overwritten until staff approves!
        HouseholdRow household = loadHouseholdRow(familyHouseholdId);
        assertThat(household).isNotNull();
        assertThat(household.streetLine1()).isEqualTo("425 Maple Grove Dr");
        assertThat(household.city()).isEqualTo("Ann Arbor");
        assertThat(household.postalCode()).isEqualTo("48104");

        // Submitting confirmation (even in residency_review) unlocks the gated schedule
        HttpResponse<String> unlocked = parent.get("/portal/students/" + studentTwoId);
        assertThat(unlocked.statusCode()).isEqualTo(200);
        assertThat(unlocked.body()).contains("Honors Biology");
    }

    @Test
    void unlinkedUserAndCrossFamilyGuardianReceiveForbidden() throws Exception {
        // 1) Completely unlinked user gets 403 on GET /portal/confirm
        Browser unlinked = new Browser("198.51.100.33");
        unlinked.signInWithOtp("unlinked@confirm-web.test");
        HttpResponse<String> unlinkedGet = unlinked.get("/portal/confirm");
        assertThat(unlinkedGet.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(unlinkedGet);

        // 2) Guardian from another family gets 403 when trying to view or submit for studentOneId
        Browser otherParent = new Browser("198.51.100.34");
        otherParent.signInWithOtp("other-parent@confirm-web.test");
        HttpResponse<String> ownPage = otherParent.get("/portal/confirm");
        assertThat(ownPage.statusCode()).isEqualTo(200);
        String otherCsrf = extractCsrf(ownPage.body());

        HttpResponse<String> crossGet = otherParent.get("/portal/confirm?studentId=" + studentOneId);
        assertThat(crossGet.statusCode()).isEqualTo(403);

        HttpResponse<String> crossPost = otherParent.post("/portal/confirm/" + studentOneId, Map.of(
                "_csrf", otherCsrf,
                "handbookAcknowledged", "true",
                "eSignedName", "Marcus Neighbor"));
        assertThat(crossPost.statusCode()).isEqualTo(403);
    }

    private record ConfirmationRow(
            String status,
            boolean addressChanged,
            String proposedAddressJson,
            String eSignedName,
            boolean eSignedAtNotNull) {}

    private record HouseholdRow(String streetLine1, String city, String postalCode) {}

    private static ConfirmationRow loadConfirmationRow(long studentId) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                PreparedStatement ps = c.prepareStatement("""
                        SELECT status, address_changed, proposed_address_json, e_signed_name, e_signed_at
                        FROM dbo.annual_data_confirmations
                        WHERE student_id = ?
                        """)) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ConfirmationRow(
                        rs.getString("status"),
                        rs.getBoolean("address_changed"),
                        rs.getString("proposed_address_json"),
                        rs.getString("e_signed_name"),
                        rs.getTimestamp("e_signed_at") != null);
            }
        }
    }

    private static HouseholdRow loadHouseholdRow(long householdId) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                PreparedStatement ps = c.prepareStatement("""
                        SELECT street_line_1, city, postal_code
                        FROM dbo.households
                        WHERE id = ?
                        """)) {
            ps.setLong(1, householdId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new HouseholdRow(
                        rs.getString("street_line_1"),
                        rs.getString("city"),
                        rs.getString("postal_code"));
            }
        }
    }

    private static void assertRenderedPortalHygiene(String label, String html) {
        assertThat(html).as(label + " byte-0 doctype").startsWith("<!DOCTYPE html>");
        assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count())
                .as(label + " exactly one <header>").isEqualTo(1);
        assertThat(Pattern.compile("<main[\\s>]").matcher(html).results().count())
                .as(label + " exactly one <main>").isEqualTo(1);
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " exactly one <h1>").isEqualTo(1);
        assertThat(html).as(label + " zero inline svg").doesNotContain("<svg");
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as(label + " zero inline style").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as(label + " zero inline event").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as(label + " zero inline script").isFalse();
        assertThat(html.toLowerCase(Locale.ROOT)).as(label + " zero teal")
                .doesNotContain("--ui-teal")
                .doesNotContain("#007278")
                .doesNotContain("#077568");
        assertThat(html).as(label + " zero forbidden buttons")
                .doesNotContain("app-button--raised")
                .doesNotContain("app-button--outlined");
        assertNoBannedWords(label, html);
    }

    private static void assertNoStoreHeaders(HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(response.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
    }

    private static void assertNoBannedWords(String label, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as(label + " must not contain " + banned).doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private final class Browser {
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> page = get("/sign-in");
            assertThat(page.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email",
                    Map.of("_csrf", extractCsrf(page.body()), "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify",
                    Map.of("_csrf", extractCsrf(requested.body()), "email", email, "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        private void addCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void storeCookies(HttpResponse<?> resp) {
            for (String header : resp.headers().allValues("Set-Cookie")) {
                String pair = header.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || header.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    private static long queryLong(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                PreparedStatement ps = c.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("confirm-web", "Huron Valley Schools", Set.of(HOST),
                SharedSqlServer.jdbcUrl(db), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class, HydrogenSessionConfig.class, SignInController.class,
        PortalsDomainConfig.class, PortalChromeLoader.class, PortalController.class,
        PublicOlrService.class, AnnualDataConfirmationService.class, PortalDataConfirmationController.class,
        PrivacyBlurController.class, PrivacyBlurFilter.class, AccessLogWebConfig.class, AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        PortalsDomainConfig.PortalClockOverride portalClockOverride() {
            return new PortalsDomainConfig.PortalClockOverride(
                    Clock.fixed(Instant.parse("2026-09-10T14:00:00Z"), PortalAccessService.DISTRICT_ZONE));
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(8, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            TenantDescriptor tenant = district();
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
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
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
            return (district, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
