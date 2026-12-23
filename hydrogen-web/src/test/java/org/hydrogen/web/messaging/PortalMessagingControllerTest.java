package org.hydrogen.web.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.messaging.FamilyMessageTranslator;
import org.hydrogen.domain.messaging.FamilyMessagingService;
import org.hydrogen.domain.messaging.MessagingDomainConfig;
import org.hydrogen.domain.messaging.MessagingModels.CreateThreadRequest;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.TranslationProvider;
import org.hydrogen.domain.outreach.OutreachDomainConfig;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalChromeModel;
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
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Full Spring Security + SQL Server Spring Session + JTE HTTP integration test for the Family Portal
 * Messaging Inbox, Threaded View, and Weekly Digest Preferences UI ({@code T2-05}, Track 11C):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations} and {@code @AuditsStudentAccess(action = "portal_messaging")}
 *       on controller and all 5 handlers;</li>
 *   <li>Cross-family {@code 403} isolation and non-guardian {@code 403} isolation;</li>
 *   <li>FERPA Age-18 transfer-of-rights gating on inbox, thread view ({@code 403}), and reply POST ({@code 403}),
 *       unblocking once an active adult consent waiver is recorded;</li>
 *   <li>Arabic ({@code ar}) RTL rendering ({@code dir="rtl"}), original/translated view toggle, quiet-hours notice,
 *       and verified reply persistence;</li>
 *   <li>Weekly Digest self-service preferences persistence ({@code enabled}, {@code deliveryChannel},
 *       {@code preferredLanguage}, {@code includeGrades}, {@code includeAttendance}, {@code includeBalances});</li>
 *   <li>CSRF enforcement, {@code Cache-Control: private, no-store}, {@code Vary: Cookie}, strict CSP,
 *       single {@code <h1>}, zero student names in {@code <title>}, {@code data-pii-blur}, zero teal, and
 *       zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = PortalMessagingControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "spring.main.allow-bean-definition-overriding=true",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "hydrogen.messaging.translation.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class PortalMessagingControllerTest {

    private static final String HOST = "portal-msg.test";
    private static final String SLUG = "portal-msg";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final List<String> ALL_STUDENT_NAME_PARTS = List.of(
            "Sofia", "Morales", "Ethan", "Lucas", "Park", "Layla", "Hassan");

    private static final String SOFIA_STAFF_BODY =
            "Sofia did an excellent job on today's biology lab and turned in her chart early.";
    private static final String ETHAN_PRIVATE_BODY =
            "ETHAN_AGE_18_CONFIDENTIAL_BODY_9914_MUST_NOT_LEAK";
    private static final String AR_STAFF_ENGLISH_BODY =
            "Layla is ready for Friday's algebra presentation. Please remind her to bring her notebook.";
    private static final String AR_TRANSLATED_BODY =
            "ليلى مستعدة لعرض الجبر يوم الجمعة. يرجى تذكيرها بإحضار دفترها.";
    private static final String AR_GUARDIAN_REPLY =
            "شكراً جزيلاً على التحديث، سنحرص على إحضار الدفتر يوم الجمعة.";

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolId;
    private static long sectionId;
    private static long teacherUser;

    // Family A: Elena Morales -> minor Sofia (allowed) + adult Ethan (19, no waiver initially).
    private static long guardianAUser;
    private static long guardianAId;
    private static long sofiaStudentId;
    private static long ethanAdultStudentId;
    private static long sofiaThreadId;
    private static long ethanAdultThreadId;

    // Family B: David Park -> minor Lucas (cross-family isolation).
    private static long guardianBUser;
    private static long guardianBId;
    private static long lucasStudentId;
    private static long lucasThreadId;

    // Family C: Amira Hassan (preferred_language = ar) -> minor Layla (RTL + translation testing).
    private static long guardianCUser;
    private static long guardianCId;
    private static long laylaStudentId;
    private static long laylaArThreadId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    FamilyMessagingService messagingService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("t205_portal_msg_web");
        dbOps = SharedSqlServer.createDatabase("t205_portal_msg_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        LocalDate today = LocalDate.of(2026, 12, 14);
        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Lakeshore District')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Lakeshore High', N'08501')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearId + ", N'Fall Term', '2026-08-25', '2027-01-25')");
        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolId + ", N'ALG2', N'Algebra II', 1.00)");
        sectionId = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', N'Room 210', 1)");

        teacherUser = userWithRole("teacher@portal-msg.test", "Ms. Harper", "teacher", schoolId);
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherUser).update();

        // Family A: Elena Morales -> Sofia (15) + Ethan (19, FERPA Age-18 locked without waiver).
        guardianAUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'elena.morales@portal-msg.test', N'Elena Morales', N'active')");
        guardianAId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + guardianAUser + ", N'Elena', N'Morales', N'elena.morales@portal-msg.test', N'+17345550111', N'en')");
        sofiaStudentId = studentAt(schoolId, yearId, "PM-101", "9985100101", "Sofia", "Morales", today.minusYears(15), "10");
        ethanAdultStudentId = studentAt(schoolId, yearId, "PM-102", "9985100102", "Ethan", "Morales", today.minusYears(19), "12");
        linkGuardian(sofiaStudentId, guardianAId, "Mother", true, "[]");
        linkGuardian(ethanAdultStudentId, guardianAId, "Mother", true, "[]");
        enrollInSection(sofiaStudentId, sectionId, LocalDate.of(2026, 8, 25));
        enrollInSection(ethanAdultStudentId, sectionId, LocalDate.of(2026, 8, 25));

        // Family B: David Park -> Lucas (15).
        guardianBUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'david.park@portal-msg.test', N'David Park', N'active')");
        guardianBId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + guardianBUser + ", N'David', N'Park', N'david.park@portal-msg.test', N'+17345550122', N'en')");
        lucasStudentId = studentAt(schoolId, yearId, "PM-201", "9985100201", "Lucas", "Park", today.minusYears(15), "10");
        linkGuardian(lucasStudentId, guardianBId, "Father", true, "[]");
        enrollInSection(lucasStudentId, sectionId, LocalDate.of(2026, 8, 25));

        // Family C: Amira Hassan (ar) -> Layla (14).
        guardianCUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'amira.hassan@portal-msg.test', N'Amira Hassan', N'active')");
        guardianCId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + guardianCUser + ", N'Amira', N'Hassan', N'amira.hassan@portal-msg.test', N'+17345550133', N'ar')");
        laylaStudentId = studentAt(schoolId, yearId, "PM-301", "9985100301", "Layla", "Hassan", today.minusYears(14), "9");
        linkGuardian(laylaStudentId, guardianCId, "Mother", true, "[]");
        enrollInSection(laylaStudentId, sectionId, LocalDate.of(2026, 8, 25));

        // Seed an historical thread for Ethan (created before he turned 18) directly in SQL so FERPA Age-18 gating is exercised.
        ethanAdultThreadId = insert("""
                INSERT INTO dbo.family_message_threads
                    (school_id, student_id, guardian_id, section_id, staff_user_id, subject, status, last_message_at)
                VALUES (%d, %d, %d, %d, %d, N'Senior Seminar Check-In', N'open', SYSUTCDATETIME())
                """.formatted(schoolId, ethanAdultStudentId, guardianAId, sectionId, teacherUser));
        jdbc.sql("""
                INSERT INTO dbo.family_messages
                    (thread_id, sender_role, sender_user_id, original_language, original_body, translation_provider, notify_status)
                VALUES (?, N'staff', ?, N'en', ?, N'none', N'sent')
                """).params(ethanAdultThreadId, teacherUser, ETHAN_PRIVATE_BODY).update();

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
    void routeSweepAuditsStudentAccessAndBackwardCompatiblePortalChrome() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        int auditedHandlers = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (hm.getBeanType().equals(PortalMessagingController.class)) {
                AuditsStudentAccess marker =
                        AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), AuditsStudentAccess.class);
                assertThat(marker)
                        .as("@AuditsStudentAccess on PortalMessagingController#%s", hm.getMethod().getName())
                        .isNotNull();
                assertThat(marker.action()).isEqualTo("portal_messaging");
                auditedHandlers++;
            }
        }
        assertThat(auditedHandlers).isEqualTo(5);

        // Verify PortalChromeModel backward-compatible 10-arg constructor and Messages tab helper.
        PortalChromeModel legacy = new PortalChromeModel(
                "Family Portal", false, List.of(), 42L, PortalChromeModel.TAB_MESSAGES,
                true, true, true, true, 1);
        assertThat(legacy.showMessages()).isTrue();
        assertThat(legacy.unreadMessageCount()).isZero();
        assertThat(legacy.switchHrefFor(77L)).isEqualTo("/portal/messages?studentId=77");

        PortalChromeModel withBadge = legacy.withMessages(true, 4);
        assertThat(withBadge.unreadMessageCount()).isEqualTo(4);

        // Verify static template hygiene across our owned JTE templates and portals/nav.jte.
        for (Path jtePath : List.of(
                Path.of("src/main/jte/messaging/portal_inbox.jte"),
                Path.of("src/main/jte/messaging/portal_thread.jte"),
                Path.of("src/main/jte/messaging/portal_digest_prefs.jte"),
                Path.of("src/main/jte/portals/nav.jte"))) {
            String src = Files.readString(jtePath);
            assertThat(src).as(jtePath.toString()).doesNotContain("<svg");
            assertThat(src).as(jtePath.toString()).doesNotContainPattern("(?i)\\sstyle\\s*=");
            assertThat(src).as(jtePath.toString()).doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
            assertThat(src.toLowerCase(Locale.ROOT)).as("zero teal in " + jtePath)
                    .doesNotContain("--ui-teal").doesNotContain("007278").doesNotContain("teal");
            assertCopyClean(jtePath.toString(), src);
        }

        // Seed active threads through the domain service (exercises quiet-hours & ZDR Arabic translation).
        sofiaThreadId = messagingService.createOrReuseThread(
                ds, teacherUser,
                new CreateThreadRequest(sofiaStudentId, guardianAId, sectionId,
                        "Biology Lab Update", SOFIA_STAFF_BODY, MessagingLanguage.EN))
                .thread().id();

        lucasThreadId = messagingService.createOrReuseThread(
                ds, teacherUser,
                new CreateThreadRequest(lucasStudentId, guardianBId, sectionId,
                        "Algebra Quiz Review", "Lucas completed his review sheet.", MessagingLanguage.EN))
                .thread().id();

        laylaArThreadId = messagingService.createOrReuseThread(
                ds, teacherUser,
                new CreateThreadRequest(laylaStudentId, guardianCId, sectionId,
                        "Friday Algebra Presentation", AR_STAFF_ENGLISH_BODY, MessagingLanguage.EN))
                .thread().id();
    }

    @Test
    @Order(2)
    void inboxShowsAllowedChildrenFerpaAge18BannerAndBlocksCrossFamilyAndNonGuardians() throws Exception {
        // 1) Guardian A (Elena) opens /portal/messages: sees Sofia's thread, unread badge, FERPA 18+ banner, digest link.
        Browser guardianA = new Browser("198.51.100.31");
        guardianA.signInWithOtp("elena.morales@portal-msg.test");

        HttpResponse<String> inbox = guardianA.get("/portal/messages");
        assertThat(inbox.statusCode()).isEqualTo(200);
        assertNoStoreAndCsp(inbox);
        assertPortalPageHygiene("GET /portal/messages", inbox.body());
        assertThat(inbox.body())
                .contains("Biology Lab Update")
                .contains("data-pii-blur>Sofia Morales")
                .contains("1 unread")
                .contains("/portal/digest-preferences")
                .contains("FERPA Age-18")
                .doesNotContain("Senior Seminar Check-In")
                .doesNotContain(ETHAN_PRIVATE_BODY)
                .doesNotContain("Algebra Quiz Review")
                .doesNotContain("Lucas Park");

        // 2) Guardian A opening Age-18 locked Ethan's thread gets 403 with lock banner and ZERO message bodies!
        HttpResponse<String> ethanBlocked = guardianA.get("/portal/messages/" + ethanAdultThreadId);
        assertThat(ethanBlocked.statusCode()).isEqualTo(403);
        assertNoStoreAndCsp(ethanBlocked);
        assertPortalPageHygiene("GET /portal/messages/age18", ethanBlocked.body());
        assertThat(ethanBlocked.body())
                .contains("FERPA Age-18")
                .doesNotContain(ETHAN_PRIVATE_BODY)
                .doesNotContain("Senior Seminar Check-In");

        // 3) Guardian A attempting to POST reply to Age-18 locked Ethan's thread gets 403 with zero DB write!
        String csrfA = extractCsrf(inbox.body());
        long ethanMsgsBefore = countMessagesInThread(ethanAdultThreadId);
        HttpResponse<String> ethanReplyBlocked = guardianA.post("/portal/messages/" + ethanAdultThreadId, Map.of(
                "_csrf", csrfA,
                "body", "Should be rejected by FERPA Age-18 gate",
                "originalLanguage", "en"));
        assertThat(ethanReplyBlocked.statusCode()).isEqualTo(403);
        assertThat(countMessagesInThread(ethanAdultThreadId)).isEqualTo(ethanMsgsBefore);

        // 4) Cross-family isolation: Guardian B (David) gets 403 on Guardian A's thread GET, POST, filter, and digest prefs!
        Browser guardianB = new Browser("198.51.100.32");
        guardianB.signInWithOtp("david.park@portal-msg.test");

        HttpResponse<String> bInbox = guardianB.get("/portal/messages");
        assertThat(bInbox.statusCode()).isEqualTo(200);
        String csrfB = extractCsrf(bInbox.body());
        assertThat(bInbox.body())
                .contains("Algebra Quiz Review")
                .doesNotContain("Biology Lab Update")
                .doesNotContain("Sofia Morales");

        assertThat(guardianB.get("/portal/messages/" + sofiaThreadId).statusCode()).isEqualTo(403);
        assertThat(guardianB.post("/portal/messages/" + sofiaThreadId, Map.of(
                "_csrf", csrfB,
                "body", "Cross-family intrusion attempt",
                "originalLanguage", "en")).statusCode()).isEqualTo(403);
        assertThat(guardianB.get("/portal/messages?studentId=" + sofiaStudentId).statusCode()).isEqualTo(403);
        assertThat(guardianB.post("/portal/digest-preferences", Map.of(
                "_csrf", csrfB,
                "studentId", Long.toString(sofiaStudentId),
                "enabled", "true",
                "deliveryChannel", "email",
                "preferredLanguage", "en")).statusCode()).isEqualTo(403);

        // 5) Non-guardian (teacher) receives 403 on all family portal messaging endpoints.
        Browser teacher = new Browser("198.51.100.33");
        teacher.signInWithOtp("teacher@portal-msg.test");
        assertThat(teacher.get("/portal/messages").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/portal/messages/" + sofiaThreadId).statusCode()).isEqualTo(403);
        assertThat(teacher.get("/portal/digest-preferences").statusCode()).isEqualTo(403);

        // 6) Granting an active FERPA adult consent waiver immediately unblocks Ethan's thread for Guardian A!
        jdbc.sql("""
                INSERT INTO dbo.student_ferpa_waivers
                    (student_id, guardian_id, waiver_type, effective_on, expires_on, recorded_by_user_id, note)
                VALUES (?, ?, N'student_consent', ?, NULL, ?, N'Adult consent granted in test')
                """).params(ethanAdultStudentId, guardianAId, Date.valueOf(LocalDate.of(2026, 12, 1)), teacherUser).update();

        HttpResponse<String> ethanUnblocked = guardianA.get("/portal/messages/" + ethanAdultThreadId);
        assertThat(ethanUnblocked.statusCode()).isEqualTo(200);
        assertNoStoreAndCsp(ethanUnblocked);
        assertPortalPageHygiene("GET /portal/messages/age18-waived", ethanUnblocked.body());
        assertThat(ethanUnblocked.body())
                .contains("Senior Seminar Check-In")
                .contains(ETHAN_PRIVATE_BODY);
    }

    @Test
    @Order(3)
    void arabicRtlRenderingTranslationToggleQuietHoursCsrfAndReplyPersistence() throws Exception {
        Browser guardianC = new Browser("198.51.100.34");
        guardianC.signInWithOtp("amira.hassan@portal-msg.test");

        // 1) Default dual view shows Arabic RTL translated pane + original English verbatim + toggle links + quiet hours notice.
        HttpResponse<String> threadPage = guardianC.get("/portal/messages/" + laylaArThreadId);
        assertThat(threadPage.statusCode()).isEqualTo(200);
        assertNoStoreAndCsp(threadPage);
        assertPortalPageHygiene("GET /portal/messages/ar (both)", threadPage.body());
        assertThat(threadPage.body())
                .contains("dir=\"rtl\"")
                .contains("lang=\"ar\"")
                .contains(AR_TRANSLATED_BODY)
                .contains(AR_STAFF_ENGLISH_BODY)
                .contains("?view=translated")
                .contains("?view=original")
                .contains("Quiet hours")
                .contains("data-pii-blur>Layla Hassan");

        // 2) Translated-only and original-only toggles both render cleanly with zero inline JS.
        HttpResponse<String> translatedOnly = guardianC.get("/portal/messages/" + laylaArThreadId + "?view=translated");
        assertThat(translatedOnly.statusCode()).isEqualTo(200);
        assertPortalPageHygiene("GET /portal/messages/ar (translated)", translatedOnly.body());
        assertThat(translatedOnly.body())
                .contains("dir=\"rtl\"")
                .contains(AR_TRANSLATED_BODY)
                .contains("Show original message");

        HttpResponse<String> originalOnly = guardianC.get("/portal/messages/" + laylaArThreadId + "?view=original");
        assertThat(originalOnly.statusCode()).isEqualTo(200);
        assertPortalPageHygiene("GET /portal/messages/ar (original)", originalOnly.body());
        assertThat(originalOnly.body())
                .contains(AR_STAFF_ENGLISH_BODY)
                .contains("Show translated message");

        // 3) POST reply without CSRF is rejected with 403 Forbidden.
        HttpResponse<String> noCsrf = guardianC.post("/portal/messages/" + laylaArThreadId, Map.of(
                "body", AR_GUARDIAN_REPLY,
                "originalLanguage", "ar"));
        assertThat(noCsrf.statusCode()).isEqualTo(403);

        // 4) POST reply with CSRF succeeds (303), persists Arabic original verbatim, and follows absolute/relative Location cleanly.
        String csrfC = extractCsrf(threadPage.body());
        HttpResponse<String> replyResp = guardianC.post("/portal/messages/" + laylaArThreadId, Map.of(
                "_csrf", csrfC,
                "body", AR_GUARDIAN_REPLY,
                "originalLanguage", "ar"));
        assertThat(replyResp.statusCode()).isEqualTo(303);
        assertNoStoreHeaders(replyResp);

        String redirectTarget = toLocalPathAndQuery(location(replyResp));
        assertThat(redirectTarget).startsWith("/portal/messages/" + laylaArThreadId);

        HttpResponse<String> afterReply = guardianC.get(redirectTarget);
        assertThat(afterReply.statusCode()).isEqualTo(200);
        assertPortalPageHygiene("GET /portal/messages/ar (after reply)", afterReply.body());
        assertThat(afterReply.body())
                .contains(AR_GUARDIAN_REPLY)
                .contains("dir=\"rtl\"");

        String storedLang = jdbc.sql("""
                SELECT TOP (1) original_language
                FROM dbo.family_messages
                WHERE thread_id = ? AND sender_role = N'guardian'
                ORDER BY id DESC
                """).param(laylaArThreadId).query(String.class).single();
        assertThat(storedLang).isEqualTo("ar");
    }

    @Test
    @Order(4)
    void digestPreferencesPersistenceCsrfAndFerpaAccessLogging() throws Exception {
        Browser guardianA = new Browser("198.51.100.35");
        guardianA.signInWithOtp("elena.morales@portal-msg.test");

        HttpResponse<String> prefsPage = guardianA.get("/portal/digest-preferences");
        assertThat(prefsPage.statusCode()).isEqualTo(200);
        assertNoStoreAndCsp(prefsPage);
        assertPortalPageHygiene("GET /portal/digest-preferences", prefsPage.body());
        assertThat(prefsPage.body())
                .contains("Weekly Digest Preferences")
                .contains("name=\"enabled\"")
                .contains("name=\"deliveryChannel\"")
                .contains("name=\"preferredLanguage\"")
                .contains("name=\"includeGrades\"")
                .contains("name=\"includeAttendance\"")
                .contains("name=\"includeBalances\"");

        // 1) POST without CSRF is blocked with 403.
        HttpResponse<String> noCsrf = guardianA.post("/portal/digest-preferences", Map.of(
                "enabled", "true",
                "deliveryChannel", "email_and_sms",
                "preferredLanguage", "es"));
        assertThat(noCsrf.statusCode()).isEqualTo(403);

        // 2) POST with CSRF saves enabled=true, email_and_sms, ar, includeGrades=true, includeAttendance=false, includeBalances=true.
        String csrf = extractCsrf(prefsPage.body());
        HttpResponse<String> saved = guardianA.post("/portal/digest-preferences", Map.of(
                "_csrf", csrf,
                "enabled", "true",
                "deliveryChannel", "email_and_sms",
                "preferredLanguage", "ar",
                "includeGrades", "true",
                "includeBalances", "true"));
        assertThat(saved.statusCode()).isEqualTo(303);
        assertNoStoreHeaders(saved);

        String redirectPath = toLocalPathAndQuery(location(saved));
        assertThat(redirectPath).startsWith("/portal/digest-preferences");

        // Verify persisted row in SQL Server.
        Map<String, Object> row = jdbc.sql("""
                SELECT enabled, delivery_channel, preferred_language,
                       include_grades, include_attendance, include_balances
                FROM dbo.family_digest_preferences
                WHERE guardian_id = ? AND student_id IS NULL
                """).param(guardianAId).query().singleRow();
        assertThat(row.get("enabled")).isEqualTo(Boolean.TRUE);
        assertThat(row.get("delivery_channel")).isEqualTo("email_and_sms");
        assertThat(row.get("preferred_language")).isEqualTo("ar");
        assertThat(row.get("include_grades")).isEqualTo(Boolean.TRUE);
        assertThat(row.get("include_attendance")).isEqualTo(Boolean.FALSE);
        assertThat(row.get("include_balances")).isEqualTo(Boolean.TRUE);

        HttpResponse<String> reloaded = guardianA.get(redirectPath);
        assertThat(reloaded.statusCode()).isEqualTo(200);
        assertPortalPageHygiene("GET /portal/digest-preferences (reloaded)", reloaded.body());
        assertThat(reloaded.body())
                .contains("Email and SMS text")
                .contains("العربية (ar)");

        // 3) Updating again to paused + portal_only + bn updates the existing household row cleanly.
        String csrf2 = extractCsrf(reloaded.body());
        HttpResponse<String> paused = guardianA.post("/portal/digest-preferences", Map.of(
                "_csrf", csrf2,
                "deliveryChannel", "portal_only",
                "preferredLanguage", "bn",
                "includeGrades", "true"));
        assertThat(paused.statusCode()).isEqualTo(303);

        Map<String, Object> row2 = jdbc.sql("""
                SELECT enabled, delivery_channel, preferred_language,
                       include_grades, include_attendance, include_balances
                FROM dbo.family_digest_preferences
                WHERE guardian_id = ? AND student_id IS NULL
                """).param(guardianAId).query().singleRow();
        assertThat(row2.get("enabled")).isEqualTo(Boolean.FALSE);
        assertThat(row2.get("delivery_channel")).isEqualTo("portal_only");
        assertThat(row2.get("preferred_language")).isEqualTo("bn");
        assertThat(row2.get("include_grades")).isEqualTo(Boolean.TRUE);
        assertThat(row2.get("include_attendance")).isEqualTo(Boolean.FALSE);
        assertThat(row2.get("include_balances")).isEqualTo(Boolean.FALSE);

        // 4) FERPA access log captured portal_messaging events.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            long audited = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'portal_messaging'")
                    .query(Long.class).single();
            assertThat(audited).isGreaterThanOrEqualTo(1L);
        });
    }

    // ---- Assertions & Helpers --------------------------------------------------------------------------

    private static void assertNoStoreHeaders(HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(response.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
    }

    private static void assertNoStoreAndCsp(HttpResponse<String> response) {
        assertNoStoreHeaders(response);
        Optional<String> csp = response.headers().firstValue("Content-Security-Policy");
        assertThat(csp).isPresent();
        assertThat(csp.get()).contains("script-src").doesNotContain("'unsafe-inline'");
    }

    private static void assertPortalPageHygiene(String label, String html) {
        assertThat(html.stripLeading()).as(label + " doctype").startsWith("<!DOCTYPE html>");
        assertThat(html).as(label + " zero staff chrome")
                .doesNotContain("orbit-deck2")
                .doesNotContain("orbit-megamenu")
                .doesNotContain("ADMINISTRATIVE PORTAL")
                .doesNotContain("/css/skins/orbit.css")
                .doesNotContain("/js/skins/orbit.js");
        assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count())
                .as(label + " single <header>").isEqualTo(1);
        assertThat(Pattern.compile("<main[\\s>]").matcher(html).results().count())
                .as(label + " single <main>").isEqualTo(1);
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " single <h1>").isEqualTo(1);

        // Zero student names in <title>.
        Matcher title = Pattern.compile("<title>([^<]*)</title>").matcher(html);
        assertThat(title.find()).as(label + " <title> present").isTrue();
        String titleText = title.group(1);
        for (String namePart : ALL_STUDENT_NAME_PARTS) {
            assertThat(titleText).as(label + " <title> must not leak student name " + namePart)
                    .doesNotContainIgnoringCase(namePart);
        }

        // Strict CSP & Orbit Flat markup hygiene.
        assertThat(html).as(label + " zero inline style=").doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).as(label + " zero inline event handlers").doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).as(label + " zero inline <svg>").doesNotContainPattern("(?i)<svg[\\s>]");
        assertThat(html).as(label + " zero inline <script> without src")
                .doesNotContainPattern("(?i)<script(?![^>]*\\bsrc\\s*=)[^>]*>");
        assertThat(html.toLowerCase(Locale.ROOT)).as(label + " zero teal tokens")
                .doesNotContain("#007278")
                .doesNotContain("#077568")
                .doesNotContain("--ui-teal");
        assertCopyClean(label, html);
    }

    private static void assertCopyClean(String label, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as(label + " must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String location(HttpResponse<String> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    /** Handles both relative and absolute {@code Location} URIs (e.g., {@code http://portal-msg.test/portal/...}). */
    private static String toLocalPathAndQuery(String locationHeader) {
        URI uri = URI.create(locationHeader);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        String query = uri.getRawQuery();
        return query == null || query.isEmpty() ? path : path + "?" + query;
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private static long countMessagesInThread(long threadId) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.family_messages WHERE thread_id = ?")
                .param(threadId).query(Long.class).single();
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
                """).params(sid, schoolId, schoolYearId, gradeLevel).update();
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
                .params(studentId, sectionId, Date.valueOf(startDate)).update();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Lakeshore District", Set.of(HOST),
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

        HttpResponse<String> get(String pathOrUrl) throws Exception {
            String localPath = pathOrUrl.startsWith("http") ? toLocalPathAndQuery(pathOrUrl) : pathOrUrl;
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + localPath))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String pathOrUrl, Map<String, String> form) throws Exception {
            String localPath = pathOrUrl.startsWith("http") ? toLocalPathAndQuery(pathOrUrl) : pathOrUrl;
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + localPath))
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

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        StudentScopeService.class,
        OutreachDomainConfig.class,
        PortalsDomainConfig.class,
        PortalChromeLoader.class,
        MessagingDomainConfig.class,
        PortalMessagingController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        /** Deterministic clock inside quiet hours (22:30 America/Detroit on 2026-12-14 -> 2026-12-15T03:30:00Z). */
        private static final Clock FIXED_CLOCK =
                Clock.fixed(Instant.parse("2026-12-15T03:30:00Z"), PortalAccessService.DISTRICT_ZONE);

        @Bean
        PortalsDomainConfig.PortalClockOverride portalClockOverride() {
            return new PortalsDomainConfig.PortalClockOverride(FIXED_CLOCK);
        }

        @Bean
        OutreachDomainConfig.OutreachClockSupplier outreachClockSupplier() {
            return () -> FIXED_CLOCK;
        }

        @Bean
        FamilyMessageTranslator familyMessageTranslator() {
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
                                MessagingLanguage.AR, AR_TRANSLATED_BODY, TranslationProvider.BEDROCK_ZDR);
                    }
                    if (request.targetLanguage() == MessagingLanguage.EN
                            && request.sourceLanguage() == MessagingLanguage.AR) {
                        return TranslationResult.of(
                                MessagingLanguage.EN,
                                "Thank you very much for the update, we will make sure to bring the notebook Friday.",
                                TranslationProvider.BEDROCK_ZDR);
                    }
                    return TranslationResult.notTranslated();
                }
            };
        }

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
    }
}
