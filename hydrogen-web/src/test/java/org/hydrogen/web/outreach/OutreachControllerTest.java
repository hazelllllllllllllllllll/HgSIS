package org.hydrogen.web.outreach;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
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
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.outreach.OutreachDomainConfig;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.StudentScopeService;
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
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Full Spring Boot HTTP + Spring Security + CSRF + JTE + Privacy Blur + FERPA access-log integration
 * tests for {@link OutreachController} on real SQL Server.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = OutreachControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class OutreachControllerTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant DAYTIME =
            ZonedDateTime.of(2026, 9, 16, 10, 15, 0, 0, DETROIT).toInstant();
    private static final LocalDate CALLOUT_DATE = LocalDate.of(2026, 9, 16);

    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String BLUR_COOKIE = "hydrogen_privacy_blur=1";

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbDistrict;
    private static String dbOps;
    private static TenantPoolManager testPools;

    private static long schoolAId;
    private static long schoolBId;
    private static long schoolYearId;

    private static long districtAdminId;
    private static long schoolAAdminId;
    private static long schoolBAdminId;
    private static long teacherId;
    private static long clerkId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        dbDistrict = SharedSqlServer.createDatabase("m5_outreach_web");
        dbOps = SharedSqlServer.createDatabase("m5_outreach_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateDistrict(district(), new DriverManagerDataSource(
                jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password()));
        migrator.migrateOps(new DriverManagerDataSource(
                jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'outreach-web', N'Huron Valley Schools')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        schoolAId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Lakeland High')");
        schoolBId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Milford High')");

        districtAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@webout.test', N'Dana Superintendent')");
        schoolAAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'lakeland@webout.test', N'Liam Principal')");
        schoolBAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'milford@webout.test', N'Mina Principal')");
        teacherId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@webout.test', N'Tara Teacher')");
        clerkId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'clerk@webout.test', N'Cleo Clerk')");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(schoolAAdminId, "school_admin", schoolAId);
        assignRole(schoolBAdminId, "school_admin", schoolBId);
        assignRole(teacherId, "teacher", schoolAId);
        // A bare outreach.use role: it may send routine messages and record opt-outs, nothing more.
        assignRole(clerkId, "attendance_clerk", schoolAId);

        // Two siblings at School A sharing guardian phone +17345550151 + one student whose guardian is custody-restricted
        long sib1 = enrollStudent("LK-101", "Clara", "Quillfeather", "10", schoolAId);
        long sib2 = enrollStudent("LK-102", "Owen", "Quillfeather", "12", schoolAId);
        long restrictedStu = enrollStudent("LK-103", "Zane", "Vaulted", "10", schoolAId);
        long schoolBStu = enrollStudent("MF-201", "Nora", "Milfordson", "11", schoolBId);

        long gShared = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Hannah', N'Quillfeather', N'hannah.q@example.org', N'+17345550151', N'mobile')
                """);
        long gRestricted = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Blocked', N'CustodyParent', N'blocked.custody@example.org', N'+17345550159', N'mobile')
                """);
        long gSchoolB = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'devon', N'MilfordParent', N'devon.m@example.org', N'+17345550251', N'mobile')
                """);

        execute("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                VALUES
                    (%d, %d, N'Mother', 1, 1, N'[]'),
                    (%d, %d, N'Mother', 1, 1, N'[]'),
                    (%d, %d, N'Father', 0, 0, N'["custody_restricted","no_contact"]'),
                    (%d, %d, N'Parent', 1, 1, N'[]')
                """.formatted(
                sib1, gShared,
                sib2, gShared,
                restrictedStu, gRestricted,
                schoolBStu, gSchoolB));

        // Both siblings absent unexcused on CALLOUT_DATE at School A:
        execute("""
                INSERT INTO dbo.daily_attendances
                    (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio)
                VALUES
                    (%d, %d, '%s', N'absent_unexcused', 0, 360, 0.0000),
                    (%d, %d, '%s', N'absent_unexcused', 0, 360, 0.0000),
                    (%d, %d, '%s', N'absent_unexcused', 0, 360, 0.0000)
                """.formatted(
                sib1, schoolAId, CALLOUT_DATE,
                sib2, schoolAId, CALLOUT_DATE,
                restrictedStu, schoolAId, CALLOUT_DATE));
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbDistrict);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void passesAccessLogRouteSweepAndEnforcesCsrfNoStoreAndCrossSchool403() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        // Teacher without outreach.use gets 403
        Browser teacher = new Browser("198.51.100.10");
        teacher.signInWithOtp("teacher@webout.test");
        assertThat(teacher.get("/outreach").statusCode()).isEqualTo(403);

        // School B admin creates a broadcast at School B
        Browser schoolBAdmin = new Browser("198.51.100.11");
        schoolBAdmin.signInWithOtp("milford@webout.test");
        HttpResponse<String> bNew = schoolBAdmin.get("/outreach/new");
        assertThat(bNew.statusCode()).isEqualTo(200);
        assertNoStore(bNew);

        // POST without CSRF token is refused with 403
        assertThat(schoolBAdmin.post("/outreach", Map.of(
                "schoolId", Long.toString(schoolBId),
                "priority", "routine",
                "channels", "email",
                "title", "No CSRF",
                "bodyText", "Should fail")).statusCode()).isEqualTo(403);

        HttpResponse<String> bCreated = schoolBAdmin.post("/outreach", Map.of(
                "_csrf", extractCsrf(bNew.body()),
                "schoolId", Long.toString(schoolBId),
                "priority", "routine",
                "channels", "email",
                "title", "Milford Bell Change",
                "bodyText", "Assembly schedule on Friday."));
        assertThat(bCreated.statusCode()).isEqualTo(303);
        String bLocation = bCreated.headers().firstValue("Location").orElseThrow();
        long schoolBBroadcastId = Long.parseLong(bLocation.replaceAll("^/outreach/(\\d+).*$", "$1"));

        // School A admin CANNOT view School B filter, open School B broadcast, broadcast to School B,
        // broadcast district-wide (blank schoolId), or trigger attendance callouts for School B -> all 403!
        Browser schoolAAdmin = new Browser("198.51.100.12");
        schoolAAdmin.signInWithOtp("lakeland@webout.test");

        HttpResponse<String> aConsole = schoolAAdmin.get("/outreach");
        assertThat(aConsole.statusCode()).isEqualTo(200);
        assertNoStore(aConsole);
        assertThat(aConsole.body()).doesNotContain("Milford Bell Change");
        String aCsrf = extractCsrf(aConsole.body());

        assertThat(schoolAAdmin.get("/outreach?schoolId=" + schoolBId).statusCode()).isEqualTo(403);
        assertThat(schoolAAdmin.get("/outreach/" + schoolBBroadcastId).statusCode()).isEqualTo(403);

        assertThat(schoolAAdmin.post("/outreach", Map.of(
                "_csrf", aCsrf,
                "schoolId", Long.toString(schoolBId),
                "priority", "routine",
                "channels", "email",
                "title", "Cross School Blast",
                "bodyText", "Forbidden")).statusCode()).isEqualTo(403);

        assertThat(schoolAAdmin.post("/outreach", Map.of(
                "_csrf", aCsrf,
                "schoolId", "",
                "priority", "routine",
                "channels", "email",
                "title", "District Wide Attempt",
                "bodyText", "Forbidden")).statusCode()).isEqualTo(403);

        assertThat(schoolAAdmin.post("/outreach/attendance-callouts", Map.of(
                "_csrf", aCsrf,
                "schoolId", Long.toString(schoolBId),
                "attendanceDate", CALLOUT_DATE.toString(),
                "channels", "voice,sms")).statusCode()).isEqualTo(403);

        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(accessActions("/outreach")).contains("viewed_outreach_console|200|" + schoolAAdminId);
            assertThat(accessActions("/outreach/" + schoolBBroadcastId))
                    .contains("viewed_outreach_broadcast|403|" + schoolAAdminId);
        });
    }

    @Test
    void composeEmergencyBroadcastOptOutLedgerAttendanceCalloutPrivacyBlurAndCopyHygieneWorkEndToEnd()
            throws Exception {
        Browser schoolAAdmin = new Browser("198.51.100.25");
        schoolAAdmin.signInWithOtp("lakeland@webout.test");

        HttpResponse<String> console0 = schoolAAdmin.get("/outreach");
        String csrf = extractCsrf(console0.body());

        // 1) Record manual SMS STOP opt-out for +17345550151 via POST /outreach/opt-outs
        HttpResponse<String> optOutSaved = schoolAAdmin.post("/outreach/opt-outs", Map.of(
                "_csrf", csrf,
                "channel", "sms",
                "destination", "(734) 555-0151",
                "action", "opt_out"));
        assertThat(optOutSaved.statusCode()).isEqualTo(303);
        assertThat(optOutSaved.headers().firstValue("Location")).hasValue("/outreach?notice=opt_out_saved");

        // 2) Preview & launch an EMERGENCY broadcast across SMS + Voice + Email:
        //    SMS must show suppressed_carrier_stop (never overridden!), Voice & Email queued,
        //    and custody-restricted Blocked CustodyParent (+17345550159) completely excluded!
        HttpResponse<String> previewPage = schoolAAdmin.post("/outreach", Map.of(
                "_csrf", csrf,
                "intent", "preview",
                "schoolId", Long.toString(schoolAId),
                "priority", "emergency",
                "channels", "sms,voice,email",
                "title", "Severe Weather Shelter",
                "bodyText", "Students are sheltering safely inside Lakeland High."));
        assertThat(previewPage.statusCode()).isEqualTo(200);
        assertNoStore(previewPage);
        assertThat(previewPage.body()).contains("Audience &amp; Compliance Preview");

        HttpResponse<String> launched = schoolAAdmin.post("/outreach", Map.of(
                "_csrf", extractCsrf(previewPage.body()),
                "intent", "send",
                "schoolId", Long.toString(schoolAId),
                "priority", "emergency",
                "channels", "sms,voice,email",
                "title", "Severe Weather Shelter",
                "bodyText", "Students are sheltering safely inside Lakeland High."));
        assertThat(launched.statusCode()).isEqualTo(303);
        String showPath = launched.headers().firstValue("Location").orElseThrow();
        assertThat(showPath).startsWith("/outreach/");

        // Fetch show page with Privacy Blur cookie enabled!
        HttpResponse<String> blurredShow = schoolAAdmin.getWithExtraCookie(showPath, BLUR_COOKIE);
        assertThat(blurredShow.statusCode()).isEqualTo(200);
        assertNoStore(blurredShow);
        String showHtml = blurredShow.body();

        assertThat(showHtml).contains("is-privacy-blurred");
        assertThat(showHtml.indexOf("is-privacy-blurred")).isLessThan(showHtml.indexOf("<script"));
        assertThat(showHtml).contains("suppressed_carrier_stop");
        assertThat(showHtml).doesNotContain("CustodyParent").doesNotContain("+17345550159");
        // Guardian name, student name, and destination are wrapped in data-pii-blur elements
        for (String pii : List.of("Quillfeather, Hannah", "+17345550151", "hannah.q@example.org")) {
            assertThat(showHtml)
                    .as("%s wrapped in data-pii-blur", pii)
                    .containsPattern("<span[^>]*data-pii-blur[^>]*>[^<]*" + Pattern.quote(pii));
        }

        // 3) Trigger unexcused attendance callout for School A on CALLOUT_DATE:
        //    2 absent siblings deduplicate to 1 Voice queued + 1 SMS suppressed_opt_out; custody-restricted excluded!
        HttpResponse<String> calloutTriggered = schoolAAdmin.post("/outreach/attendance-callouts", Map.of(
                "_csrf", extractCsrf(showHtml),
                "schoolId", Long.toString(schoolAId),
                "attendanceDate", CALLOUT_DATE.toString(),
                "channels", "voice,sms"));
        assertThat(calloutTriggered.statusCode()).isEqualTo(303);
        String calloutShowPath = calloutTriggered.headers().firstValue("Location").orElseThrow();
        // Running the same school and date again is refused: no household is called twice.
        HttpResponse<String> calloutRepeated = schoolAAdmin.post("/outreach/attendance-callouts", Map.of(
                "_csrf", extractCsrf(showHtml),
                "schoolId", Long.toString(schoolAId),
                "attendanceDate", CALLOUT_DATE.toString(),
                "channels", "voice,sms"));
        assertThat(calloutRepeated.statusCode()).isEqualTo(422);
        assertThat(calloutRepeated.body()).contains("already");

        HttpResponse<String> calloutShow = schoolAAdmin.get(calloutShowPath);
        assertThat(calloutShow.statusCode()).isEqualTo(200);
        assertThat(calloutShow.body())
                .contains("Attendance Callout")
                .contains("suppressed_opt_out")
                .doesNotContain("+17345550159");

        // 4) Revoke opt-out and verify console renders all three sections cleanly with zero banned words
        HttpResponse<String> optOutRevoked = schoolAAdmin.post("/outreach/opt-outs", Map.of(
                "_csrf", extractCsrf(calloutShow.body()),
                "channel", "sms",
                "destination", "+17345550151",
                "action", "revoke"));
        assertThat(optOutRevoked.statusCode()).isEqualTo(303);
        assertThat(optOutRevoked.headers().firstValue("Location")).hasValue("/outreach?notice=opt_out_revoked");

        List<String> hits = new ArrayList<>();
        for (Path jte : filesUnder(Path.of("src/main/jte/outreach"), ".jte")) {
            hits.addAll(bannedWordsIn(jte.toString(), Files.readString(jte)));
        }
        for (String path : List.of("/outreach", "/outreach/new", showPath.split("\\?")[0], calloutShowPath.split("\\?")[0])) {
            HttpResponse<String> page = schoolAAdmin.getWithExtraCookie(path, BLUR_COOKIE);
            assertThat(page.statusCode()).as(path).isEqualTo(200);
            assertNoStore(page);
            String html = page.body();
            // Exactly one <header> and one <h1> landmark per b3c_shell page
            assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count()).as(path + " <header>").isEqualTo(1);
            assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).as(path + " <h1>").isEqualTo(1);
            assertThat(html).doesNotContain("null");
            hits.addAll(bannedWordsIn("GET " + path, html));
        }
        assertThat(hits).as("banned words in outreach templates and rendered pages").isEmpty();
    }

    @Test
    void aBareOutreachUseClerkCanRecordButNeverRevokeAnOptOutOrSendAnEmergency() throws Exception {
        Browser clerk = new Browser("198.51.100.40");
        clerk.signInWithOtp("clerk@webout.test");

        // The clerk is a real outreach user: console loads and a routine preview and opt-out record work...
        HttpResponse<String> console = clerk.get("/outreach");
        assertThat(console.statusCode()).isEqualTo(200);
        assertThat(console.body()).doesNotContain("Revoke opt-out");
        String csrf = extractCsrf(console.body());
        assertThat(clerk.post("/outreach", Map.of(
                "_csrf", csrf, "intent", "preview", "schoolId", Long.toString(schoolAId),
                "priority", "routine", "channels", "email",
                "title", "Clerk Routine", "bodyText", "Picture day.")).statusCode()).isEqualTo(200);
        assertThat(clerk.post("/outreach/opt-outs", Map.of(
                "_csrf", csrf, "channel", "sms", "destination", "+17345550271", "action", "opt_out"))
                .statusCode()).isEqualTo(303);

        // ...but lifting an opt-out and sending an emergency are refused, even as a preview.
        assertThat(clerk.post("/outreach/opt-outs", Map.of(
                "_csrf", csrf, "channel", "sms", "destination", "+17345550271", "action", "revoke"))
                .statusCode()).isEqualTo(403);
        assertThat(optOutRow("+17345550271")).isEqualTo("1|staff_override");
        assertThat(clerk.post("/outreach", Map.of(
                "_csrf", csrf, "intent", "preview", "schoolId", Long.toString(schoolAId),
                "priority", "emergency", "channels", "email",
                "title", "Clerk Emergency", "bodyText", "Shelter in place.")).statusCode()).isEqualTo(403);
        assertThat(clerk.post("/outreach", Map.of(
                "_csrf", csrf, "intent", "send", "schoolId", Long.toString(schoolAId),
                "priority", "emergency", "channels", "email",
                "title", "Clerk Emergency", "bodyText", "Shelter in place.")).statusCode()).isEqualTo(403);
        assertThat(clerk.get("/outreach/new").body()).doesNotContain("value=\"emergency\"");
    }

    @Test
    void nobodyEvenAnAdministratorCanRevokeACarrierStop() throws Exception {
        long student = enrollStudent("MF-262", "Pia", "Stopsmith", "08", schoolBId);
        long guardian = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Rae', N'Stopsmith', N'rae.stopsmith@example.org', N'+17345550261', N'mobile')
                """);
        execute("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                + "VALUES (" + student + ", " + guardian + ", N'Parent', 1, 1)");
        execute("INSERT INTO dbo.sms_opt_outs (phone_e164, opted_out, source, last_keyword) "
                + "VALUES (N'+17345550261', 1, N'inbound_stop', N'STOP')");

        for (String email : List.of("milford@webout.test", "dadmin@webout.test")) {
            Browser admin = new Browser(email.startsWith("milford") ? "198.51.100.41" : "198.51.100.42");
            admin.signInWithOtp(email);
            HttpResponse<String> page = admin.get("/outreach");
            assertThat(page.statusCode()).isEqualTo(200);
            assertThat(admin.post("/outreach/opt-outs", Map.of(
                    "_csrf", extractCsrf(page.body()), "channel", "sms",
                    "destination", "(734) 555-0261", "action", "revoke")).statusCode())
                    .as("%s may not lift a carrier STOP", email)
                    .isEqualTo(403);
            assertThat(optOutRow("+17345550261")).isEqualTo("1|inbound_stop");
        }
    }

    @Test
    void theOptOutLedgerOnlyShowsContactsOfFamiliesInTheActorsOwnSchools() throws Exception {
        long student = enrollStudent("MF-263", "Quin", "Ledgerton", "08", schoolBId);
        long guardian = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Lee', N'Ledgerton', N'lee.ledgerton@example.org', N'+17345550262', N'mobile')
                """);
        execute("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                + "VALUES (" + student + ", " + guardian + ", N'Parent', 1, 1)");
        execute("INSERT INTO dbo.sms_opt_outs (phone_e164, opted_out, source, last_keyword) "
                + "VALUES (N'+17345550262', 1, N'staff_override', N'STOP')");

        Browser schoolA = new Browser("198.51.100.43");
        schoolA.signInWithOtp("lakeland@webout.test");
        assertThat(schoolA.get("/outreach").body()).doesNotContain("+17345550262");

        Browser schoolB = new Browser("198.51.100.44");
        schoolB.signInWithOtp("milford@webout.test");
        assertThat(schoolB.get("/outreach").body()).contains("+17345550262");

        Browser district = new Browser("198.51.100.45");
        district.signInWithOtp("dadmin@webout.test");
        assertThat(district.get("/outreach").body()).contains("+17345550262");
    }

    private static String optOutRow(String phone) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password());
                var ps = c.prepareStatement("SELECT opted_out, source FROM dbo.sms_opt_outs WHERE phone_e164 = ?")) {
            ps.setString(1, phone);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? (rs.getBoolean(1) ? "1" : "0") + "|" + rs.getString(2) : "absent";
            }
        }
    }

    private static void assertNoStore(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private static List<String> bannedWordsIn(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return BANNED_WORDS.stream()
                .filter(w -> lower.contains(w.toLowerCase(Locale.ROOT)))
                .map(w -> where + " contains \"" + w + "\"")
                .toList();
    }

    private static List<Path> filesUnder(Path root, String suffix) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(suffix)).sorted().toList();
        }
    }

    private final class Browser {
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> signInPage = get("/sign-in");
            assertThat(signInPage.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email", Map.of(
                    "_csrf", extractCsrf(signInPage.body()),
                    "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify", Map.of(
                    "_csrf", extractCsrf(requested.body()),
                    "email", email,
                    "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            return getWithExtraCookie(path, null);
        }

        HttpResponse<String> getWithExtraCookie(String path, String extraCookie) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", "outreach-web.test")
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            addCookies(req, extraCookie);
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
                    .header("X-Forwarded-Host", "outreach-web.test")
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            addCookies(req, null);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        private void addCookies(HttpRequest.Builder req, String extraCookie) {
            List<String> parts = new ArrayList<>();
            cookies.forEach((k, v) -> parts.add(k + "=" + v));
            if (extraCookie != null && !extraCookie.isBlank()) {
                parts.add(extraCookie);
            }
            if (!parts.isEmpty()) {
                req.header("Cookie", String.join("; ", parts));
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

    private static long enrollStudent(String sisId, String first, String last, String grade, long schoolId)
            throws SQLException {
        long studentId = insert("""
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'active')
                """.formatted(schoolId, sisId, first, last, grade));
        execute("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (%d, %d, %d, N'%s', 1, N'home', 1.00, '2026-08-25', N'active')
                """.formatted(studentId, schoolId, schoolYearId, grade));
        return studentId;
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + userId + ", id, " + (schoolId == null ? "NULL" : schoolId)
                + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
    }

    private static List<String> accessActions(String path) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password());
                var ps = c.prepareStatement(
                        "SELECT action, http_status, user_id FROM dbo.access_log_entries WHERE path = ?")) {
            ps.setString(1, path);
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1) + "|" + rs.getInt(2) + "|" + rs.getString(3));
                }
            }
            return rows;
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        jdbcUrl(dbDistrict), SharedSqlServer.username(), SharedSqlServer.password());
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("outreach-web", "Huron Valley Schools", Set.of("outreach-web.test"),
                jdbcUrl(dbDistrict), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        RoleService.class,
        RoleRepository.class,
        StudentScopeService.class,
        EnrollmentDomainConfig.class,
        OutreachDomainConfig.class,
        OutreachWeb.class,
        OutreachController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        OutreachDomainConfig.OutreachClockSupplier outreachClockSupplier() {
            return () -> Clock.fixed(DAYTIME, DETROIT);
        }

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
            return OpsDataSourceProvider.multi(new DriverManagerDataSource(
                    jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));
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
            return (slug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
