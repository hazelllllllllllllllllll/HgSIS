package org.hydrogen.web.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.atomic.AtomicReference;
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
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.messaging.FamilyMessageTranslator;
import org.hydrogen.domain.messaging.MessagingDomainConfig;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunChannel;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunStatus;
import org.hydrogen.domain.messaging.MessagingModels.DigestSummaryCounts;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.TranslationProvider;
import org.hydrogen.domain.messaging.WeeklyFamilyDigestService;
import org.hydrogen.domain.outreach.OutreachDomainConfig;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Full Spring Security + SQL Server Spring Session + JTE HTTP integration test for
 * {@link StaffMessagingController} ({@code T2-05}, {@code V089}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations}, {@link AuditsStudentAccess} across all 7 routes,
 *       and live {@code dbo.access_log_entries} verification;</li>
 *   <li>Unauthenticated {@code 401} / sign-in gate, CSRF {@code 403}, {@code Cache-Control: private, no-store},
 *       {@code Vary: Cookie}, strict nonce-based CSP, and Orbit Flat UI markup hygiene;</li>
 *   <li>{@code own_classes} teacher isolation ({@code 403} on non-rostered student and another teacher's thread),
 *       custody/{@code no_contact} block ({@code 403}), and FERPA Age-18 suppression ({@code 403});</li>
 *   <li>Dual-language thread view (original + ZDR-translated {@code ar} with {@code dir="rtl"}) and quiet-hours
 *       deferral badge;</li>
 *   <li>School admin thread status transitions ({@code locked}/{@code open}) and {@code /messages/digests}
 *       health ledger + multilingual Arabic RTL preview.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = StaffMessagingControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "hydrogen.messaging.translation.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class StaffMessagingControllerTest {

    private static final String HOST = "messages-web.test";
    private static final String SLUG = "messages-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant DAYTIME_UTC =
            ZonedDateTime.of(2026, 10, 16, 14, 0, 0, 0, DETROIT).toInstant();
    private static final Instant QUIET_HOURS_UTC =
            ZonedDateTime.of(2026, 10, 16, 22, 30, 0, 0, DETROIT).toInstant();
    private static final LocalDate DIGEST_FRIDAY = LocalDate.of(2026, 10, 16);

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final List<String> ALL_STUDENT_NAME_PARTS = List.of(
            "Layla", "Hassan", "Omar", "Bennet", "Nadia", "Kovacs", "Devon", "Mercer", "Maya", "Solis");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();
    static final AtomicReference<Instant> TEST_NOW = new AtomicReference<>(DAYTIME_UTC);

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long schoolB;
    private static long section1;
    private static long section2;

    private static long studentA1; // Section 1 (Teacher 1), Arabic guardian
    private static long guardianA1;
    private static long studentRestricted; // Section 1 (Teacher 1), no_contact guardian
    private static long guardianRestricted;
    private static long studentAdult; // Section 1 (Teacher 1), FERPA Age-18 (no waiver)
    private static long guardianAdult;
    private static long studentA2; // Section 2 (Teacher 2 ONLY — not reachable by Teacher 1!)
    private static long guardianA2;
    private static long studentB1; // School B (not reachable by School A staff!)
    private static long guardianB1;

    private static long createdThreadId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    WeeklyFamilyDigestService digestService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() {
        TEST_NOW.set(DAYTIME_UTC);
        db = SharedSqlServer.createDatabase("t205_msg_web");
        dbOps = SharedSqlServer.createDatabase("t205_msg_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Cedar Grove District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Cedar Grove Elementary', N'09101')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Riverbend Middle', N'09102')");

        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                + "VALUES (" + yearId + ", N'Fall Term', '2026-08-25', '2027-01-20')");

        long courseMath = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'MATH5', N'Grade 5 Math', 1.00)");
        long courseArt = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'ART5', N'Grade 5 Art', 1.00)");

        section1 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseMath + ", N'01', N'Room 101', 1)");
        section2 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseArt + ", N'02', N'Room 204', 1)");

        userWithRole("sadmin.a@msg-web.test", "Principal Alvarez", "school_admin", schoolA);
        long teacher1 = userWithRole("teacher1@msg-web.test", "Ms. Lin", "teacher", schoolA);
        long teacher2 = userWithRole("teacher2@msg-web.test", "Mr. Brooks", "teacher", schoolA);
        userWithRole("nurse@msg-web.test", "RN Kim", "school_nurse", null);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(section1, teacher1).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(section2, teacher2).update();

        // Student A1 (Section 1, Arabic guardian)
        studentA1 = studentAt(schoolA, yearId, "MG-101", "9981200101", "Layla", "Hassan", LocalDate.of(2015, 4, 10), "5");
        guardianA1 = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + "N'Samira', N'Hassan', N'samira.hassan@msg-web.test', N'+17345550111', N'ar')");
        linkGuardian(studentA1, guardianA1, "Mother", true, "[]");
        enrollInSection(studentA1, section1, LocalDate.of(2026, 8, 25));

        // Student Restricted (Section 1, no_contact guardian)
        studentRestricted = studentAt(schoolA, yearId, "MG-102", "9981200102", "Nadia", "Kovacs", LocalDate.of(2015, 6, 20), "5");
        guardianRestricted = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + "N'Victor', N'Kovacs', N'victor.kovacs@msg-web.test', N'+17345550112', N'en')");
        linkGuardian(studentRestricted, guardianRestricted, "Father", true, "[\"no_contact\"]");
        enrollInSection(studentRestricted, section1, LocalDate.of(2026, 8, 25));

        // Student Adult (Section 1, 20 years old, FERPA Age-18 with NO waiver)
        studentAdult = studentAt(schoolA, yearId, "MG-103", "9981200103", "Devon", "Mercer", LocalDate.of(2006, 5, 1), "12");
        guardianAdult = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + "N'Patricia', N'Mercer', N'patricia.mercer@msg-web.test', N'+17345550113', N'en')");
        linkGuardian(studentAdult, guardianAdult, "Mother", true, "[]");
        enrollInSection(studentAdult, section1, LocalDate.of(2026, 8, 25));

        // Student A2 (Section 2 ONLY — Teacher 2's class, NOT Teacher 1's class)
        studentA2 = studentAt(schoolA, yearId, "MG-201", "9981200201", "Omar", "Bennet", LocalDate.of(2015, 9, 5), "5");
        guardianA2 = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + "N'Hannah', N'Bennet', N'hannah.bennet@msg-web.test', N'+17345550121', N'es')");
        linkGuardian(studentA2, guardianA2, "Mother", true, "[]");
        enrollInSection(studentA2, section2, LocalDate.of(2026, 8, 25));

        // Student B1 (School B)
        studentB1 = studentAt(schoolB, yearId, "MG-301", "9981200301", "Maya", "Solis", LocalDate.of(2013, 3, 12), "7");
        guardianB1 = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + "N'Elena', N'Solis', N'elena.solis@msg-web.test', N'+17345550131', N'es')");
        linkGuardian(studentB1, guardianB1, "Mother", true, "[]");

        // Disable MFA requirement for privileged roles so OTP sign-in works cleanly in tests.
        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0").update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    @Order(1)
    void routeSweepAuditsStudentAccessAndUnauthenticatedGateHold() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        int auditedHandlers = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (hm.getBeanType().equals(StaffMessagingController.class)) {
                AuditsStudentAccess marker =
                        AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), AuditsStudentAccess.class);
                if (marker == null) {
                    marker = AnnotatedElementUtils.findMergedAnnotation(hm.getBeanType(), AuditsStudentAccess.class);
                }
                assertThat(marker)
                        .as("@AuditsStudentAccess on StaffMessagingController#%s", hm.getMethod().getName())
                        .isNotNull();
                assertThat(marker.action()).isNotBlank();
                auditedHandlers++;
            }
        }
        assertThat(auditedHandlers).isEqualTo(7);

        // Unauthenticated API/non-HTML request gets 401; browser request gets 302 to /sign-in.
        Browser anon = new Browser("198.51.100.10");
        assertThat(anon.getWithAccept("/messages", "application/json").statusCode()).isEqualTo(401);
        HttpResponse<String> anonHtml = anon.get("/messages");
        assertThat(anonHtml.statusCode()).isEqualTo(302);
        assertThat(resolveLocation(anonHtml)).startsWith("/sign-in");
    }

    @Test
    @Order(2)
    void enforcesOwnClassesTeacherIsolationCustodyBlockFerpaAge18SuppressionAndCsrf() throws Exception {
        // Unauthorized role (school_nurse lacks messaging.*) receives 403 across all routes.
        Browser nurse = new Browser("198.51.100.11");
        nurse.signInWithOtp("nurse@msg-web.test");
        assertThat(nurse.get("/messages").statusCode()).isEqualTo(403);
        assertThat(nurse.get("/messages/new").statusCode()).isEqualTo(403);
        assertThat(nurse.get("/messages/digests").statusCode()).isEqualTo(403);

        // Teacher 1 (own_classes, Section 1) opens /messages/new.
        Browser t1 = new Browser("198.51.100.12");
        t1.signInWithOtp("teacher1@msg-web.test");

        HttpResponse<String> composer = t1.get("/messages/new");
        assertThat(composer.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /messages/new", composer);
        assertPageHygiene("GET /messages/new", composer.body());
        assertThat(composer.body())
                .contains("data-pii-blur")
                .contains("Layla Hassan")
                .contains("Samira Hassan")
                .doesNotContain("Omar Bennet")
                .doesNotContain("Maya Solis");

        // Verify restricted and FERPA-18 pairs are excluded from the contactable <select> picker.
        Matcher selectMatcher = Pattern.compile(
                "<select[^>]*id=\"msg-recipient-key\"[^>]*>(.*?)</select>", Pattern.DOTALL).matcher(composer.body());
        assertThat(selectMatcher.find()).isTrue();
        String pickerHtml = selectMatcher.group(1);
        assertThat(pickerHtml)
                .contains(studentA1 + ":" + guardianA1 + ":" + section1)
                .doesNotContain(studentRestricted + ":" + guardianRestricted)
                .doesNotContain(studentAdult + ":" + guardianAdult)
                .doesNotContain(studentA2 + ":" + guardianA2);

        String csrf = extractCsrf(composer.body());

        // Missing CSRF on POST /messages is refused with 403.
        assertThat(t1.post("/messages", Map.of(
                "recipientKey", studentA1 + ":" + guardianA1 + ":" + section1,
                "subject", "Missing CSRF",
                "body", "Should fail without CSRF",
                "originalLanguage", "en")).statusCode()).isEqualTo(403);

        // own_classes isolation: Teacher 1 CANNOT message Teacher 2's student (studentA2) -> 403!
        assertThat(t1.post("/messages", Map.of(
                "_csrf", csrf,
                "studentId", Long.toString(studentA2),
                "guardianId", Long.toString(guardianA2),
                "sectionId", Long.toString(section2),
                "subject", "Out of roster",
                "body", "Blocked by own_classes",
                "originalLanguage", "en")).statusCode()).isEqualTo(403);

        // Cross-school isolation: Teacher 1 CANNOT message School B student -> 403!
        assertThat(t1.post("/messages", Map.of(
                "_csrf", csrf,
                "studentId", Long.toString(studentB1),
                "guardianId", Long.toString(guardianB1),
                "subject", "Other school",
                "body", "Blocked by school scope",
                "originalLanguage", "en")).statusCode()).isEqualTo(403);

        // Custody / no_contact block: Teacher 1 CANNOT message restricted guardian -> 403!
        assertThat(t1.post("/messages", Map.of(
                "_csrf", csrf,
                "studentId", Long.toString(studentRestricted),
                "guardianId", Long.toString(guardianRestricted),
                "sectionId", Long.toString(section1),
                "subject", "Restricted link",
                "body", "Blocked by no_contact",
                "originalLanguage", "en")).statusCode()).isEqualTo(403);

        // FERPA Age-18 suppression: Teacher 1 CANNOT message adult student's guardian without waiver -> 403!
        assertThat(t1.post("/messages", Map.of(
                "_csrf", csrf,
                "studentId", Long.toString(studentAdult),
                "guardianId", Long.toString(guardianAdult),
                "sectionId", Long.toString(section1),
                "subject", "Adult student",
                "body", "Blocked by FERPA Age-18",
                "originalLanguage", "en")).statusCode()).isEqualTo(403);

        // Teacher lacks messaging.digest_manage -> 403 on /messages/digests.
        assertThat(t1.get("/messages/digests").statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void rendersDualLanguageArabicRtlThreadQuietHoursDeferralAndBlocksOtherTeachers() throws Exception {
        TEST_NOW.set(DAYTIME_UTC);
        Browser t1 = new Browser("198.51.100.13");
        t1.signInWithOtp("teacher1@msg-web.test");

        HttpResponse<String> composer = t1.get("/messages/new");
        String csrf = extractCsrf(composer.body());

        HttpResponse<String> created = t1.post("/messages", Map.of(
                "_csrf", csrf,
                "recipientKey", studentA1 + ":" + guardianA1 + ":" + section1,
                "subject", "Math progress check-in",
                "body", "Layla did wonderful work on fractions today.",
                "originalLanguage", "en"));
        assertThat(created.statusCode()).isEqualTo(302);
        String threadLoc = resolveLocation(created);
        assertThat(threadLoc).startsWith("/messages/");

        Matcher idMatcher = Pattern.compile("^/messages/(\\d+)").matcher(threadLoc);
        assertThat(idMatcher.find()).isTrue();
        createdThreadId = Long.parseLong(idMatcher.group(1));

        HttpResponse<String> threadPage = t1.get(threadLoc);
        assertThat(threadPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /messages/{threadId}", threadPage);
        assertPageHygiene("GET /messages/{threadId}", threadPage.body());
        assertThat(threadPage.body())
                .contains("Math progress check-in")
                .contains("Layla did wonderful work on fractions today.")
                .contains("Translated (ZDR)")
                .contains("dir=\"rtl\"")
                .contains("مرحباً، هذه ترجمة معتمدة لرسالة المعلم.")
                .contains("data-pii-blur");

        // Switch clock into quiet hours (22:30 Detroit) and post a reply -> deferred quiet-hours badge!
        TEST_NOW.set(QUIET_HOURS_UTC);
        HttpResponse<String> replyResp = t1.post("/messages/" + createdThreadId, Map.of(
                "_csrf", extractCsrf(threadPage.body()),
                "body", "Please remind Layla to bring her geometry notebook tomorrow.",
                "originalLanguage", "en"));
        assertThat(replyResp.statusCode()).isEqualTo(302);
        String afterReplyLoc = resolveLocation(replyResp);
        assertThat(afterReplyLoc).startsWith("/messages/" + createdThreadId);

        HttpResponse<String> afterReplyPage = t1.get(afterReplyLoc);
        assertThat(afterReplyPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /messages/{threadId} after quiet-hours reply", afterReplyPage);
        assertPageHygiene("GET /messages/{threadId} after quiet-hours reply", afterReplyPage.body());
        assertThat(afterReplyPage.body())
                .contains("Deferred for quiet hours")
                .contains("msg-tag--deferred");

        TEST_NOW.set(DAYTIME_UTC);

        // Teacher 1 views filtered inbox (section + open status).
        HttpResponse<String> inboxResp = t1.get("/messages?sectionId=" + section1 + "&status=open");
        assertThat(inboxResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /messages", inboxResp);
        assertPageHygiene("GET /messages", inboxResp.body());
        assertThat(inboxResp.body())
                .contains("Math progress check-in")
                .contains("Deferred quiet hours")
                .contains("data-pii-blur");

        // Teacher 1 cannot lock/archive thread (lacks messaging.manage) -> 403.
        assertThat(t1.post("/messages/" + createdThreadId + "/status", Map.of(
                "_csrf", extractCsrf(afterReplyPage.body()),
                "status", "locked")).statusCode()).isEqualTo(403);

        // Teacher 2 (different own_classes teacher) CANNOT open or reply to Teacher 1's thread -> 403!
        Browser t2 = new Browser("198.51.100.14");
        t2.signInWithOtp("teacher2@msg-web.test");
        HttpResponse<String> t2Inbox = t2.get("/messages");
        assertThat(t2Inbox.statusCode()).isEqualTo(200);
        assertThat(t2Inbox.body()).doesNotContain("Math progress check-in");

        assertThat(t2.get("/messages/" + createdThreadId).statusCode()).isEqualTo(403);
        assertThat(t2.post("/messages/" + createdThreadId, Map.of(
                "_csrf", extractCsrf(t2Inbox.body()),
                "body", "Unauthorized teacher reply",
                "originalLanguage", "en")).statusCode()).isEqualTo(403);
    }

    @Test
    @Order(4)
    void schoolAdminManagesThreadStatusViewsDigestHealthAndPreviewsArabicDigest() throws Exception {
        TEST_NOW.set(DAYTIME_UTC);
        Browser admin = new Browser("198.51.100.15");
        admin.signInWithOtp("sadmin.a@msg-web.test");

        // School A admin sees school-wide threads in School A, and gets 403 for School B.
        HttpResponse<String> schoolWideInbox = admin.get("/messages?schoolId=" + schoolA + "&schoolWide=true");
        assertThat(schoolWideInbox.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /messages?schoolWide=true", schoolWideInbox);
        assertPageHygiene("GET /messages?schoolWide=true", schoolWideInbox.body());
        assertThat(schoolWideInbox.body()).contains("Math progress check-in");

        assertThat(admin.get("/messages?schoolId=" + schoolB).statusCode()).isEqualTo(403);

        // Lock thread, verify reply is blocked while locked, then reopen.
        HttpResponse<String> adminThread = admin.get("/messages/" + createdThreadId);
        assertThat(adminThread.statusCode()).isEqualTo(200);
        String adminCsrf = extractCsrf(adminThread.body());

        HttpResponse<String> lockedResp = admin.post("/messages/" + createdThreadId + "/status", Map.of(
                "_csrf", adminCsrf,
                "status", "locked"));
        assertThat(lockedResp.statusCode()).isEqualTo(302);

        HttpResponse<String> lockedPage = admin.get(resolveLocation(lockedResp));
        assertThat(lockedPage.statusCode()).isEqualTo(200);
        assertThat(lockedPage.body()).contains("Locked");

        assertThat(admin.post("/messages/" + createdThreadId, Map.of(
                "_csrf", extractCsrf(lockedPage.body()),
                "body", "Cannot reply while locked",
                "originalLanguage", "en")).statusCode()).isEqualTo(403);

        HttpResponse<String> reopenedResp = admin.post("/messages/" + createdThreadId + "/status", Map.of(
                "_csrf", extractCsrf(lockedPage.body()),
                "status", "open"));
        assertThat(reopenedResp.statusCode()).isEqualTo(302);

        // Seed two append-only digest run rows (1 sent, 1 suppressed_ferpa_age_18).
        digestService.recordDigestRun(
                ds, DIGEST_FRIDAY, schoolA, studentA1, guardianA1,
                MessagingLanguage.AR, DigestRunChannel.EMAIL, "samira.hassan@msg-web.test",
                DigestRunStatus.SENT, new DigestSummaryCounts(1, 0, false), "msg-digest-001");
        digestService.recordDigestRun(
                ds, DIGEST_FRIDAY, schoolA, studentAdult, guardianAdult,
                MessagingLanguage.EN, DigestRunChannel.EMAIL, "patricia.mercer@msg-web.test",
                DigestRunStatus.SUPPRESSED_FERPA_AGE_18, new DigestSummaryCounts(0, 0, false), null);

        // Inspect /messages/digests health ledger (zero plaintext recipient emails!).
        HttpResponse<String> digestsResp = admin.get("/messages/digests?schoolId=" + schoolA + "&weekEnding=" + DIGEST_FRIDAY);
        assertThat(digestsResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /messages/digests", digestsResp);
        assertPageHygiene("GET /messages/digests", digestsResp.body());
        assertThat(digestsResp.body())
                .contains("Sent")
                .contains("Suppressed (FERPA 18+)")
                .doesNotContain("samira.hassan@msg-web.test")
                .doesNotContain("patricia.mercer@msg-web.test");

        // Preview weekly digest in Arabic (RTL).
        HttpResponse<String> previewResp = admin.get("/messages/digests?schoolId=" + schoolA
                + "&weekEnding=" + DIGEST_FRIDAY
                + "&previewPair=" + studentA1 + ":" + guardianA1
                + "&previewLang=ar");
        assertThat(previewResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /messages/digests (preview ar)", previewResp);
        assertPageHygiene("GET /messages/digests (preview ar)", previewResp.body());
        assertThat(previewResp.body())
                .contains("dir=\"rtl\"")
                .contains("الملخص الأسبوعي للأسرة")
                .contains("data-pii-blur");

        // Digest preview for FERPA Age-18 adult student is blocked (403); out-of-scope School B is 403.
        assertThat(admin.get("/messages/digests?schoolId=" + schoolA
                + "&weekEnding=" + DIGEST_FRIDAY
                + "&previewPair=" + studentAdult + ":" + guardianAdult).statusCode()).isEqualTo(403);
        assertThat(admin.get("/messages/digests?schoolId=" + schoolB).statusCode()).isEqualTo(403);

        // Verify FERPA access log entries were recorded asynchronously.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            List<String> actions = jdbc.sql("""
                            SELECT DISTINCT action
                            FROM dbo.access_log_entries
                            WHERE action LIKE N'%staff_message%' OR action = N'viewed_weekly_digest_health'
                            """).query(String.class).list();
            assertThat(actions).contains(
                    "viewed_staff_messages_inbox",
                    "viewed_staff_message_composer",
                    "created_staff_message_thread",
                    "viewed_staff_message_thread",
                    "replied_staff_message_thread",
                    "updated_staff_message_thread_status",
                    "viewed_weekly_digest_health");
        });
    }

    // ---- Assertions & Helpers --------------------------------------------------------------------------

    private static void assertSecurityHeaders(String label, HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control"))
                .as(label + " Cache-Control")
                .hasValueSatisfying(v -> assertThat(v).contains("private, no-store"));
        assertThat(response.headers().allValues("Vary"))
                .as(label + " Vary: Cookie")
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));

        String csp = response.headers().firstValue("Content-Security-Policy").orElse("");
        assertThat(csp)
                .as(label + " strict CSP")
                .contains("default-src 'self'")
                .contains("script-src 'self' 'nonce-")
                .contains("object-src 'none'")
                .contains("frame-ancestors 'none'")
                .doesNotContain("unsafe-inline")
                .doesNotContain("unsafe-eval");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
    }

    private static void assertPageHygiene(String label, String html) {
        assertThat(html.stripLeading()).as(label + " DOCTYPE").startsWith("<!DOCTYPE html>");

        // Zero student names in <title>.
        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(titleMatcher.find()).as(label + " <title>").isTrue();
        String title = titleMatcher.group(1);
        for (String namePart : ALL_STUDENT_NAME_PARTS) {
            assertThat(title).as(label + " <title> omits student name '%s'", namePart).doesNotContain(namePart);
        }

        // Exactly one <h1>.
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " single <h1>")
                .isEqualTo(1);

        // Strict CSP & Orbit Flat markup hygiene.
        assertThat(html).as(label + " zero inline style=").doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).as(label + " zero inline event handlers").doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).as(label + " zero inline <svg>").doesNotContainPattern("(?i)<svg[\\s>]");
        assertThat(html).as(label + " zero teal tokens")
                .doesNotContain("#007278")
                .doesNotContain("#077568")
                .doesNotContain("--ui-teal");

        // Zero banned words.
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as(label + " must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    /** Handles both absolute ({@code http://host/path?q}) and relative ({@code /path?q}) Location headers. */
    private static String resolveLocation(HttpResponse<String> response) {
        String raw = response.headers().firstValue("Location").orElseThrow();
        URI uri = URI.create(raw);
        String path = uri.getRawPath();
        String query = uri.getRawQuery();
        if (path == null || path.isEmpty()) {
            return raw;
        }
        return query == null || query.isEmpty() ? path : path + "?" + query;
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long studentAt(
            long schoolId, long schoolYearId, String sisId, String uic,
            String first, String last, LocalDate birthDate, String gradeLevel) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                + first + "', N'" + last + "', '" + birthDate + "', N'" + gradeLevel + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, '2026-08-25', 1, N'home', 1.00, N'active')
                """)
                .params(sid, schoolId, schoolYearId, gradeLevel)
                .update();
        return sid;
    }

    private static void linkGuardian(
            long studentId, long guardianId, String relationship, boolean educationalRights, String flagsJson) {
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                VALUES (?, ?, ?, ?, 1, ?)
                """).params(studentId, guardianId, relationship, educationalRights, flagsJson).update();
    }

    private static void enrollInSection(long studentId, long sectionId, LocalDate startDate) {
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(studentId, sectionId, java.sql.Date.valueOf(startDate)).update();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Cedar Grove District", Set.of(HOST),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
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
            return getWithAccept(path, "text/html");
        }

        HttpResponse<String> getWithAccept(String path, String accept) throws Exception {
            URI target = path.startsWith("http")
                    ? URI.create(path)
                    : URI.create("http://127.0.0.1:" + port + path);
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept);
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            URI target = path.startsWith("http")
                    ? URI.create(path)
                    : URI.create("http://127.0.0.1:" + port + path);
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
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

    private static final class MutableClock extends Clock {
        private final ZoneId zone;

        MutableClock(ZoneId zone) {
            this.zone = zone;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(zone);
        }

        @Override
        public Instant instant() {
            return TEST_NOW.get();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        EnrollmentDomainConfig.class,
        StudentScopeService.class,
        OutreachDomainConfig.class,
        PortalsDomainConfig.class,
        MessagingDomainConfig.class,
        StaffMessagingController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(10, 4);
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

        @Bean
        OutreachDomainConfig.OutreachClockSupplier outreachClockSupplier() {
            return () -> new MutableClock(DETROIT);
        }

        @Bean
        @Primary
        FamilyMessageTranslator testZdrTranslator() {
            return new FamilyMessageTranslator() {
                @Override
                public boolean isZdrVerified() {
                    return true;
                }

                @Override
                public TranslationProvider provider() {
                    return TranslationProvider.BEDROCK_ZDR;
                }

                @Override
                public TranslationResult translate(TranslationRequest request) {
                    if (request.sourceLanguage() == request.targetLanguage()) {
                        return TranslationResult.notTranslated();
                    }
                    if (request.targetLanguage() == MessagingLanguage.AR) {
                        return TranslationResult.of(
                                MessagingLanguage.AR,
                                "مرحباً، هذه ترجمة معتمدة لرسالة المعلم.",
                                TranslationProvider.BEDROCK_ZDR);
                    }
                    return TranslationResult.of(
                            request.targetLanguage(),
                            "[" + request.targetLanguage().code() + "] " + request.text(),
                            TranslationProvider.BEDROCK_ZDR);
                }
            };
        }
    }
}
