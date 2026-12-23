package org.hydrogen.web.conferences;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import org.hydrogen.domain.conferences.ConferenceDomainConfig;
import org.hydrogen.domain.conferences.ConferenceIcsExporter;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalConferenceController;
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
 * Full Spring Security + SQL Server Spring Session + JTE HTTP integration test for Parent-Teacher
 * Conference Self-Scheduling ({@code T2-02}, {@code V086}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations} and {@link AuditsStudentAccess} audit coverage
 *       on every {@code /conferences/**} and {@code /portal/conferences/**} handler;</li>
 *   <li>Staff event creation, bulk slot generation with lunch-break exclusion, EL interpreter queue
 *       assignment/confirmation, teacher check-in desk, RBAC {@code 403} enforcement, and CSRF {@code 403};</li>
 *   <li>Family Portal sibling conflict-aware booking flow (Child 1 booked, Child 2 overlapping slot
 *       visibly disabled and rejected server-side, Child 2 non-overlapping slot booked, single {@code .ics}
 *       and combined {@code itinerary.ics} downloads with {@code text/calendar},
 *       {@code Cache-Control: private, no-store}, and {@code Vary: Cookie});</li>
 *   <li>Cross-family privacy isolation (zero other-family PII on taken slots; {@code 403} on another
 *       family's {@code .ics} and cancel endpoints) plus FERPA Age-18 and {@code no_contact} refusals;</li>
 *   <li>Strict nonce-based CSP, single {@code <h1>}, zero student names in {@code <title>}, zero inline
 *       {@code style=}/{@code on*=}/{@code <svg>}, zero teal tokens, and zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = ConferenceWebIntegrationTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class ConferenceWebIntegrationTest {

    private static final String HOST = "conferences-web.test";
    private static final String SLUG = "conferences-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final List<String> ALL_STUDENT_NAME_PARTS = List.of(
            "Sofia", "Mateo", "Morales", "Lucas", "Park", "Ethan", "Cole", "Nadia", "Shaw");
    private static final String PRIVATE_MORALES_NOTE = "PRIVATE_MORALES_FAMILY_NOTE_8821";
    private static final String VIRTUAL_LINK_T1 = "https://meet.example.edu/harper-conf-101";

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long yearId;
    private static long termId;

    private static long schoolAdmin;
    private static long counselor;
    private static long teacher1;
    private static long teacher2;
    private static long nurse; // Unauthorized for conferences.*

    // Family 1 (EL Spanish interpreter needed by default): 2 minor siblings.
    private static long guardian1User;
    private static long guardian1Id;
    private static long child1Sofia; // Teacher 1
    private static long child2Mateo; // Teacher 2

    // Family 2 (cross-family privacy isolation): 1 minor child also with Teacher 1.
    private static long guardian2User;
    private static long guardian2Id;
    private static long child3Lucas; // Teacher 1

    // Family 3 (FERPA Age-18): 19-year-old adult student with Teacher 1 and NO waiver.
    private static long age18GuardianUser;
    private static long age18GuardianId;
    private static long adultStudentEthan; // Teacher 1

    // Family 4 (no_contact restriction): minor student with Teacher 1, guardian flagged no_contact.
    private static long noContactGuardianUser;
    private static long noContactGuardianId;
    private static long restrictedStudentNadia; // Teacher 1

    // Shared across ordered tests.
    private static long eventId;
    private static long t1Slot1500Id;
    private static long t1Slot1515Id;
    private static long t2Slot1500Id;
    private static long t2Slot1515Id;
    private static long t2Slot1530Id;
    private static long sofiaBookingId;
    private static long mateoBookingId;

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
        db = SharedSqlServer.createDatabase("t202_conf_web");
        dbOps = SharedSqlServer.createDatabase("t202_conf_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        LocalDate today = LocalDate.now();
        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Maplewood District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Maplewood Elementary', N'08401')");
        yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                + today.minusMonths(2) + "', '" + today.plusMonths(8) + "', 1)");
        termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearId + ", N'Fall Term', '" + today.minusMonths(2) + "', '" + today.plusMonths(4) + "')");

        long courseMath = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'MATH5', N'Grade 5 Math', 1.00)");
        long courseSci = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'SCI4', N'Grade 4 Science', 1.00)");

        long section1 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseMath + ", N'01', N'Room 101', 1)");
        long section2 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseSci + ", N'01', N'Room 204', 1)");

        schoolAdmin = userWithRole("sadmin@conf-web.test", "Principal Carter", "school_admin", schoolA);
        counselor = userWithRole("counselor@conf-web.test", "Counselor Diaz", "counselor", schoolA);
        teacher1 = userWithRole("teacher1@conf-web.test", "Ms. Harper", "teacher", schoolA);
        teacher2 = userWithRole("teacher2@conf-web.test", "Mr. Okafor", "teacher", schoolA);
        nurse = userWithRole("nurse@conf-web.test", "RN Kim", "school_nurse", null);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(section1, teacher1).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(section2, teacher2).update();

        // Family 1: Elena Morales (Spanish EL interpreter needed) -> Sofia (Teacher 1) & Mateo (Teacher 2).
        guardian1User = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'elena.morales@conf-web.test', N'Elena Morales', N'active')");
        guardian1Id = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language, interpreter_needed) VALUES ("
                + guardian1User + ", N'Elena', N'Morales', N'elena.morales@conf-web.test', N'+17345550111', N'Spanish', 1)");
        child1Sofia = studentAt(schoolA, yearId, "CW-101", "9980100101", "Sofia", "Morales", today.minusYears(11), "5");
        child2Mateo = studentAt(schoolA, yearId, "CW-102", "9980100102", "Mateo", "Morales", today.minusYears(9), "4");
        linkGuardian(child1Sofia, guardian1Id, "Mother", true, "[]");
        linkGuardian(child2Mateo, guardian1Id, "Mother", true, "[]");
        enrollInSection(child1Sofia, section1, today.minusMonths(1));
        enrollInSection(child2Mateo, section2, today.minusMonths(1));

        // Family 2: David Park -> Lucas Park (Teacher 1).
        guardian2User = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'david.park@conf-web.test', N'David Park', N'active')");
        guardian2Id = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language, interpreter_needed) VALUES ("
                + guardian2User + ", N'David', N'Park', N'david.park@conf-web.test', N'+17345550122', N'English', 0)");
        child3Lucas = studentAt(schoolA, yearId, "CW-201", "9980100201", "Lucas", "Park", today.minusYears(11), "5");
        linkGuardian(child3Lucas, guardian2Id, "Father", true, "[]");
        enrollInSection(child3Lucas, section1, today.minusMonths(1));

        // Family 3: FERPA Age-18 adult student Ethan Cole (19 years old, no waiver).
        age18GuardianUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'patricia.cole@conf-web.test', N'Patricia Cole', N'active')");
        age18GuardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) VALUES ("
                + age18GuardianUser + ", N'Patricia', N'Cole', N'patricia.cole@conf-web.test', N'+17345550133')");
        adultStudentEthan = studentAt(schoolA, yearId, "CW-301", "9980100301", "Ethan", "Cole", today.minusYears(19), "12");
        linkGuardian(adultStudentEthan, age18GuardianId, "Mother", true, "[]");
        enrollInSection(adultStudentEthan, section1, today.minusMonths(1));

        // Family 4: no_contact guardian linked to Nadia Shaw.
        noContactGuardianUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'blocked.shaw@conf-web.test', N'Victor Shaw', N'active')");
        noContactGuardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) VALUES ("
                + noContactGuardianUser + ", N'Victor', N'Shaw', N'blocked.shaw@conf-web.test', N'+17345550144')");
        restrictedStudentNadia = studentAt(schoolA, yearId, "CW-401", "9980100401", "Nadia", "Shaw", today.minusYears(10), "5");
        linkGuardian(restrictedStudentNadia, noContactGuardianId, "Father", true, "[\"no_contact\"]");
        enrollInSection(restrictedStudentNadia, section1, today.minusMonths(1));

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
    void routeSweepAndAuditsStudentAccessCoverAllStaffAndPortalConferenceRoutes() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(14);

        Set<Class<?>> conferenceControllers = Set.of(
                StaffConferenceController.class,
                PortalConferenceController.class);
        int auditedHandlers = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (conferenceControllers.contains(hm.getBeanType())) {
                AuditsStudentAccess marker =
                        AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), AuditsStudentAccess.class);
                if (marker == null) {
                    marker = AnnotatedElementUtils.findMergedAnnotation(hm.getBeanType(), AuditsStudentAccess.class);
                }
                assertThat(marker)
                        .as("@AuditsStudentAccess on %s#%s", hm.getBeanType().getSimpleName(), hm.getMethod().getName())
                        .isNotNull();
                assertThat(marker.action()).isNotBlank();
                auditedHandlers++;
            }
        }
        assertThat(auditedHandlers).isEqualTo(14);
    }

    @Test
    @Order(2)
    void staffCreatesEventGeneratesSlotsWithBreakExclusionAndEnforcesRbacAndCsrf() throws Exception {
        // 1. Unauthorized role (school_nurse) receives 403 on all staff conference routes.
        Browser nurseBrowser = new Browser("198.51.100.30");
        nurseBrowser.signInWithOtp("nurse@conf-web.test");
        assertThat(nurseBrowser.get("/conferences?schoolId=" + schoolA).statusCode()).isEqualTo(403);
        assertThat(nurseBrowser.get("/conferences/interpreters?schoolId=" + schoolA).statusCode()).isEqualTo(403);

        // 2. School admin opens /conferences, verifies strict headers & page hygiene, and tests missing CSRF -> 403.
        Browser admin = new Browser("198.51.100.31");
        admin.signInWithOtp("sadmin@conf-web.test");

        HttpResponse<String> indexPage = admin.get("/conferences?schoolId=" + schoolA);
        assertThat(indexPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /conferences", indexPage);
        assertPageHygiene("GET /conferences", indexPage.body());

        LocalDate confDay = LocalDate.now().plusDays(10);

        // Missing CSRF token is refused with 403.
        HttpResponse<String> noCsrfCreate = admin.post("/conferences/events", Map.ofEntries(
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("title", "Should Be Blocked Without CSRF"),
                Map.entry("schoolYearId", Long.toString(yearId)),
                Map.entry("startsOn", confDay.toString()),
                Map.entry("endsOn", confDay.toString()),
                Map.entry("defaultSlotMinutes", "15"),
                Map.entry("minSiblingBufferMinutes", "10"),
                Map.entry("reminderHoursBefore", "24"),
                Map.entry("allowVirtual", "true"),
                Map.entry("status", "open")));
        assertThat(noCsrfCreate.statusCode()).isEqualTo(403);

        // Create conference event with valid CSRF (10-min sibling transition buffer, virtual allowed, open).
        String adminCsrf = extractCsrf(indexPage.body());
        HttpResponse<String> created = admin.post("/conferences/events", Map.ofEntries(
                Map.entry("_csrf", adminCsrf),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("title", "Fall Family Conferences"),
                Map.entry("description", "Meet with your child's teachers in person or online."),
                Map.entry("schoolYearId", Long.toString(yearId)),
                Map.entry("termId", Long.toString(termId)),
                Map.entry("startsOn", confDay.toString()),
                Map.entry("endsOn", confDay.toString()),
                Map.entry("defaultSlotMinutes", "15"),
                Map.entry("minSiblingBufferMinutes", "10"),
                Map.entry("reminderHoursBefore", "24"),
                Map.entry("allowVirtual", "true"),
                Map.entry("status", "open")));
        assertThat(created.statusCode()).isEqualTo(302);
        String detailLoc = location(created);
        assertThat(detailLoc).contains("/conferences/events/");
        assertThat(detailLoc).contains("notice=");

        eventId = jdbc.sql("SELECT MAX(id) FROM dbo.conference_events WHERE school_id = ?")
                .param(schoolA).query(Long.class).single();

        HttpResponse<String> detailPage = admin.get(detailLoc);
        assertThat(detailPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /conferences/events/{id}", detailPage);
        assertPageHygiene("GET /conferences/events/{id}", detailPage.body());
        assertThat(detailPage.body()).contains("Fall Family Conferences");

        // 3. Bulk-generate slots for Teacher 1 (14:30–16:00, excluding 14:45–15:00 break -> 14:30, 15:00, 15:15, 15:30, 15:45 = 5 slots).
        HttpResponse<String> genT1 = admin.post("/conferences/events/" + eventId + "/slots/generate", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(detailPage.body())),
                Map.entry("teacherUserId", Long.toString(teacher1)),
                Map.entry("slotDate", confDay.toString()),
                Map.entry("startTime", "14:30"),
                Map.entry("endTime", "16:00"),
                Map.entry("slotMinutes", "15"),
                Map.entry("breakStartTime", "14:45"),
                Map.entry("breakEndTime", "15:00"),
                Map.entry("locationLabel", "Room 101"),
                Map.entry("meetingMode", "hybrid"),
                Map.entry("virtualMeetingUrl", VIRTUAL_LINK_T1)));
        assertThat(genT1.statusCode()).isEqualTo(302);
        assertThat(location(genT1)).contains("notice=");

        HttpResponse<String> detailAfterT1 = admin.get(location(genT1));
        assertThat(detailAfterT1.statusCode()).isEqualTo(200);
        assertPageHygiene("GET /conferences/events/{id} (after T1)", detailAfterT1.body());

        // Bulk-generate slots for Teacher 2 (15:00–16:00 -> 15:00, 15:15, 15:30, 15:45 = 4 slots).
        HttpResponse<String> genT2 = admin.post("/conferences/events/" + eventId + "/slots/generate", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(detailAfterT1.body())),
                Map.entry("teacherUserId", Long.toString(teacher2)),
                Map.entry("slotDate", confDay.toString()),
                Map.entry("startTime", "15:00"),
                Map.entry("endTime", "16:00"),
                Map.entry("slotMinutes", "15"),
                Map.entry("locationLabel", "Room 204"),
                Map.entry("meetingMode", "in_person")));
        assertThat(genT2.statusCode()).isEqualTo(302);
        assertThat(location(genT2)).contains("notice=");

        // Verify slot counts in DB: Teacher 1 has 5 slots (break skipped), Teacher 2 has 4 slots.
        List<Long> t1SlotIds = jdbc.sql("""
                SELECT id FROM dbo.conference_teacher_slots
                WHERE event_id = ? AND teacher_user_id = ?
                ORDER BY starts_at ASC
                """).params(eventId, teacher1).query(Long.class).list();
        assertThat(t1SlotIds).hasSize(5);
        t1Slot1500Id = t1SlotIds.get(1); // 0=14:30, 1=15:00, 2=15:15, 3=15:30, 4=15:45
        t1Slot1515Id = t1SlotIds.get(2);

        List<Long> t2SlotIds = jdbc.sql("""
                SELECT id FROM dbo.conference_teacher_slots
                WHERE event_id = ? AND teacher_user_id = ?
                ORDER BY starts_at ASC
                """).params(eventId, teacher2).query(Long.class).list();
        assertThat(t2SlotIds).hasSize(4);
        t2Slot1500Id = t2SlotIds.get(0); // 15:00–15:15 (direct overlap with T1 15:00)
        t2Slot1515Id = t2SlotIds.get(1); // 15:15–15:30 (within 10-min sibling buffer of T1 15:00–15:15)
        t2Slot1530Id = t2SlotIds.get(2); // 15:30–15:45 (15-min gap >= 10-min buffer -> open!)

        // 4. Teacher cannot create events or open the interpreter queue (403).
        Browser teacherBrowser = new Browser("198.51.100.32");
        teacherBrowser.signInWithOtp("teacher1@conf-web.test");
        HttpResponse<String> teacherDetail = teacherBrowser.get("/conferences/events/" + eventId);
        assertThat(teacherDetail.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET teacher /conferences/events/{id}", teacherDetail);
        assertPageHygiene("GET teacher /conferences/events/{id}", teacherDetail.body());

        assertThat(teacherBrowser.get("/conferences/interpreters?schoolId=" + schoolA).statusCode()).isEqualTo(403);
        assertThat(teacherBrowser.post("/conferences/events", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(teacherDetail.body())),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("title", "Unauthorized Teacher Event"),
                Map.entry("schoolYearId", Long.toString(yearId)),
                Map.entry("startsOn", confDay.toString()),
                Map.entry("endsOn", confDay.toString()))).statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void guardianBooksTwoChildrenWithSiblingConflictGuardAndDownloadsSingleAndItineraryIcs() throws Exception {
        Browser g1 = new Browser("198.51.100.33");
        g1.signInWithOtp("elena.morales@conf-web.test");

        HttpResponse<String> portalPage = g1.get("/portal/conferences");
        assertThat(portalPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/conferences (guardian 1)", portalPage);
        assertPageHygiene("GET /portal/conferences (guardian 1)", portalPage.body());
        assertThat(portalPage.body())
                .contains("Sofia Morales")
                .contains("Mateo Morales")
                .contains("Ms. Harper")
                .contains("Mr. Okafor")
                .contains("Language interpreter preference active")
                .contains("Spanish");

        // Missing CSRF token on booking is refused with 403.
        assertThat(g1.post("/portal/conferences/book", Map.of(
                "slotId", Long.toString(t1Slot1500Id),
                "studentId", Long.toString(child1Sofia),
                "meetingMode", "virtual")).statusCode()).isEqualTo(403);

        // 1. Book Child 1 (Sofia Morales) with Teacher 1 at 15:00–15:15 (virtual, EL interpreter auto-checked).
        HttpResponse<String> bookSofia = g1.post("/portal/conferences/book", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(portalPage.body())),
                Map.entry("slotId", Long.toString(t1Slot1500Id)),
                Map.entry("studentId", Long.toString(child1Sofia)),
                Map.entry("meetingMode", "virtual"),
                Map.entry("interpreterToggleSubmitted", "1"),
                Map.entry("interpreterNeeded", "true"),
                Map.entry("interpreterLanguage", "Spanish"),
                Map.entry("guardianNotes", PRIVATE_MORALES_NOTE)));
        assertThat(bookSofia.statusCode()).isEqualTo(303);
        String sofiaRedirect = location(bookSofia);
        assertThat(sofiaRedirect).contains("notice=");
        assertThat(URLDecoder.decode(sofiaRedirect, StandardCharsets.UTF_8))
                .doesNotContain("Sofia")
                .doesNotContain("Morales");

        sofiaBookingId = jdbc.sql("""
                SELECT id FROM dbo.conference_bookings
                WHERE slot_id = ? AND student_id = ? AND status = N'confirmed'
                """).params(t1Slot1500Id, child1Sofia).query(Long.class).single();

        // 2. Reload /portal/conferences: Child 2 (Mateo)'s overlapping Teacher 2 slots show "Sibling conflict" disabled.
        HttpResponse<String> afterSofia = g1.get(sofiaRedirect);
        assertThat(afterSofia.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/conferences (after Sofia booked)", afterSofia);
        assertPageHygiene("GET /portal/conferences (after Sofia booked)", afterSofia.body());
        assertThat(afterSofia.body())
                .contains("Sibling conflict")
                .contains("disabled>Sibling conflict</button>")
                .contains("/portal/conferences/bookings/" + sofiaBookingId + ".ics")
                .contains("/portal/conferences/itinerary.ics");

        // Attempting to POST Child 2 into the overlapping 15:00–15:15 slot is rejected server-side with error notice.
        HttpResponse<String> overlapAttempt = g1.post("/portal/conferences/book", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(afterSofia.body())),
                Map.entry("slotId", Long.toString(t2Slot1500Id)),
                Map.entry("studentId", Long.toString(child2Mateo)),
                Map.entry("meetingMode", "in_person"),
                Map.entry("interpreterToggleSubmitted", "1")));
        assertThat(overlapAttempt.statusCode()).isEqualTo(303);
        assertThat(location(overlapAttempt)).contains("error=");

        // Attempting to POST Child 2 into the 15:15–15:30 slot (within 10-min buffer) is ALSO rejected server-side.
        HttpResponse<String> bufferAttempt = g1.post("/portal/conferences/book", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(afterSofia.body())),
                Map.entry("slotId", Long.toString(t2Slot1515Id)),
                Map.entry("studentId", Long.toString(child2Mateo)),
                Map.entry("meetingMode", "in_person"),
                Map.entry("interpreterToggleSubmitted", "1")));
        assertThat(bufferAttempt.statusCode()).isEqualTo(303);
        assertThat(location(bufferAttempt)).contains("error=");

        // 3. Book Child 2 (Mateo Morales) into the non-overlapping 15:30–15:45 slot with Teacher 2.
        HttpResponse<String> bookMateo = g1.post("/portal/conferences/book", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(afterSofia.body())),
                Map.entry("slotId", Long.toString(t2Slot1530Id)),
                Map.entry("studentId", Long.toString(child2Mateo)),
                Map.entry("meetingMode", "in_person"),
                Map.entry("interpreterToggleSubmitted", "1")));
        assertThat(bookMateo.statusCode()).isEqualTo(303);
        assertThat(location(bookMateo)).contains("notice=");

        mateoBookingId = jdbc.sql("""
                SELECT id FROM dbo.conference_bookings
                WHERE slot_id = ? AND student_id = ? AND status = N'confirmed'
                """).params(t2Slot1530Id, child2Mateo).query(Long.class).single();

        // 4. Download single booking .ics and combined family itinerary.ics with strict headers.
        HttpResponse<String> singleIcs = g1.getIcs("/portal/conferences/bookings/" + sofiaBookingId + ".ics");
        assertThat(singleIcs.statusCode()).isEqualTo(200);
        assertIcsHeaders("GET single booking .ics", singleIcs, "conference-" + sofiaBookingId + ".ics");
        assertThat(singleIcs.body())
                .startsWith("BEGIN:VCALENDAR\r\n")
                .contains("PRODID:" + ConferenceIcsExporter.PRODID + "\r\n")
                .contains("UID:conference-booking-" + sofiaBookingId + "@hydrogen-sis.local\r\n")
                .contains("URL:" + VIRTUAL_LINK_T1 + "\r\n")
                .endsWith("END:VCALENDAR\r\n");
        assertThat(countOccurrences(singleIcs.body(), "BEGIN:VEVENT\r\n")).isEqualTo(1);

        HttpResponse<String> itineraryIcs = g1.getIcs("/portal/conferences/itinerary.ics");
        assertThat(itineraryIcs.statusCode()).isEqualTo(200);
        assertIcsHeaders("GET family itinerary.ics", itineraryIcs, "family-conferences.ics");
        assertThat(itineraryIcs.body())
                .startsWith("BEGIN:VCALENDAR\r\n")
                .contains("UID:conference-booking-" + sofiaBookingId + "@hydrogen-sis.local\r\n")
                .contains("UID:conference-booking-" + mateoBookingId + "@hydrogen-sis.local\r\n")
                .endsWith("END:VCALENDAR\r\n");
        assertThat(countOccurrences(itineraryIcs.body(), "BEGIN:VEVENT\r\n")).isEqualTo(2);
    }

    @Test
    @Order(4)
    void staffViewsInterpreterQueueAssignsInterpreterAndChecksInBooking() throws Exception {
        // 1. Counselor views EL interpreter queue, sees Sofia Morales's Spanish request, and assigns/confirms interpreter.
        Browser counselorBrowser = new Browser("198.51.100.34");
        counselorBrowser.signInWithOtp("counselor@conf-web.test");

        HttpResponse<String> interpPage = counselorBrowser.get("/conferences/interpreters?schoolId=" + schoolA);
        assertThat(interpPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /conferences/interpreters", interpPage);
        assertPageHygiene("GET /conferences/interpreters", interpPage.body());
        assertThat(interpPage.body())
                .contains("Morales, Sofia")
                .contains("Spanish")
                .contains("data-pii-blur");

        HttpResponse<String> assignResp = counselorBrowser.post(
                "/conferences/interpreters/" + sofiaBookingId + "/assign",
                Map.ofEntries(
                        Map.entry("_csrf", extractCsrf(interpPage.body())),
                        Map.entry("schoolId", Long.toString(schoolA)),
                        Map.entry("interpreterAssignedTo", "Rosa Delgado"),
                        Map.entry("interpreterStatus", "confirmed")));
        assertThat(assignResp.statusCode()).isEqualTo(302);
        assertThat(location(assignResp)).contains("notice=");

        HttpResponse<String> interpAfter = counselorBrowser.get(location(assignResp));
        assertThat(interpAfter.statusCode()).isEqualTo(200);
        assertPageHygiene("GET /conferences/interpreters (after assign)", interpAfter.body());
        assertThat(interpAfter.body()).contains("Rosa Delgado").contains("Confirmed");

        // 2. Teacher 1 opens event detail and checks in Sofia Morales's booking.
        Browser teacherBrowser = new Browser("198.51.100.35");
        teacherBrowser.signInWithOtp("teacher1@conf-web.test");

        HttpResponse<String> detail = teacherBrowser.get("/conferences/events/" + eventId);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /conferences/events/{id} (teacher with booking)", detail);
        assertPageHygiene("GET /conferences/events/{id} (teacher with booking)", detail.body());
        assertThat(detail.body()).contains("Morales, Sofia").contains("data-pii-blur");

        HttpResponse<String> checkinResp = teacherBrowser.post(
                "/conferences/bookings/" + sofiaBookingId + "/checkin",
                Map.of(
                        "_csrf", extractCsrf(detail.body()),
                        "checkinStatus", "checked_in"));
        assertThat(checkinResp.statusCode()).isEqualTo(302);
        assertThat(location(checkinResp)).contains("notice=");

        String checkinStatus = jdbc.sql("SELECT checkin_status FROM dbo.conference_bookings WHERE id = ?")
                .param(sofiaBookingId).query(String.class).single();
        assertThat(checkinStatus).isEqualTo("checked_in");
    }

    @Test
    @Order(5)
    void crossFamilyPrivacyIsolationAndFerpaAge18AndNoContactRefusalsAreEnforced() throws Exception {
        // 1. Guardian 2 (David Park) sees ZERO Morales-family PII on Teacher 1's taken 15:00 slot
        //    and receives 403 on Guardian 1's .ics and cancel endpoints!
        Browser g2 = new Browser("198.51.100.36");
        g2.signInWithOtp("david.park@conf-web.test");

        HttpResponse<String> g2Portal = g2.get("/portal/conferences");
        assertThat(g2Portal.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/conferences (guardian 2)", g2Portal);
        assertPageHygiene("GET /portal/conferences (guardian 2)", g2Portal.body());
        assertThat(g2Portal.body())
                .contains("Lucas Park")
                .contains("Ms. Harper")
                .contains("Unavailable")
                .doesNotContain("Sofia")
                .doesNotContain("Mateo")
                .doesNotContain("Morales")
                .doesNotContain("Elena")
                .doesNotContain(PRIVATE_MORALES_NOTE)
                .doesNotContain(VIRTUAL_LINK_T1)
                .doesNotContain("bookings/" + sofiaBookingId);

        // Cross-family .ics download -> 403 Forbidden.
        HttpResponse<String> crossIcs = g2.getIcs("/portal/conferences/bookings/" + sofiaBookingId + ".ics");
        assertThat(crossIcs.statusCode()).isEqualTo(403);
        assertSecurityHeaders("GET cross-family .ics (403)", crossIcs);

        // Cross-family cancel -> 403 Forbidden.
        HttpResponse<String> crossCancel = g2.post(
                "/portal/conferences/bookings/" + sofiaBookingId + "/cancel",
                Map.of("_csrf", extractCsrf(g2Portal.body())));
        assertThat(crossCancel.statusCode()).isEqualTo(403);

        // Confirm Sofia's booking is still intact and confirmed.
        String sofiaStatus = jdbc.sql("SELECT status FROM dbo.conference_bookings WHERE id = ?")
                .param(sofiaBookingId).query(String.class).single();
        assertThat(sofiaStatus).isEqualTo("confirmed");

        // 2. FERPA Age-18 guardian (Patricia Cole -> 19-year-old Ethan Cole, no adult consent waiver):
        //    GET /portal/conferences omits Ethan and displays the FERPA lock notice; POST book -> 403 Forbidden!
        Browser age18 = new Browser("198.51.100.37");
        age18.signInWithOtp("patricia.cole@conf-web.test");

        HttpResponse<String> age18Portal = age18.get("/portal/conferences");
        assertThat(age18Portal.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/conferences (age 18 guardian)", age18Portal);
        assertPageHygiene("GET /portal/conferences (age 18 guardian)", age18Portal.body());
        assertThat(age18Portal.body())
                .contains("FERPA")
                .doesNotContain("Ethan Cole");

        // Use CSRF token from sign-in / portal page (portal shell includes CSRF in privacy-blur or sign-out form).
        String age18Csrf = extractCsrf(age18Portal.body());
        HttpResponse<String> age18Book = age18.post("/portal/conferences/book", Map.of(
                "_csrf", age18Csrf,
                "slotId", Long.toString(t1Slot1515Id),
                "studentId", Long.toString(adultStudentEthan),
                "meetingMode", "in_person"));
        assertThat(age18Book.statusCode()).isEqualTo(403);

        // 3. no_contact guardian (Victor Shaw -> Nadia Shaw with flags_json = ["no_contact"]):
        //    GET /portal/conferences shows zero eligible children; POST book -> 403 Forbidden!
        Browser noContact = new Browser("198.51.100.38");
        noContact.signInWithOtp("blocked.shaw@conf-web.test");

        HttpResponse<String> noContactPortal = noContact.get("/portal/conferences");
        assertThat(noContactPortal.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/conferences (no_contact guardian)", noContactPortal);
        assertPageHygiene("GET /portal/conferences (no_contact guardian)", noContactPortal.body());
        assertThat(noContactPortal.body()).doesNotContain("Nadia Shaw");

        HttpResponse<String> noContactBook = noContact.post("/portal/conferences/book", Map.of(
                "_csrf", extractCsrf(noContactPortal.body()),
                "slotId", Long.toString(t1Slot1515Id),
                "studentId", Long.toString(restrictedStudentNadia),
                "meetingMode", "in_person"));
        assertThat(noContactBook.statusCode()).isEqualTo(403);

        // 4. Verify FERPA access log recorded both staff conference actions and portal_conferences.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int staffLogged = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action LIKE N'%conference%'
                      AND action <> N'portal_conferences'
                    """).query(Integer.class).single();
            int portalLogged = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action = N'portal_conferences'
                    """).query(Integer.class).single();
            assertThat(staffLogged).isGreaterThanOrEqualTo(4);
            assertThat(portalLogged).isGreaterThanOrEqualTo(5);
        });
    }

    // ---- Assertions & Helpers ------------------------------------------------------------------------------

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

    private static void assertIcsHeaders(String label, HttpResponse<String> response, String expectedFilename) {
        assertThat(response.headers().firstValue("Content-Type"))
                .as(label + " Content-Type")
                .hasValueSatisfying(v -> assertThat(v.toLowerCase(Locale.ROOT)).contains("text/calendar"));
        assertThat(response.headers().firstValue("Content-Disposition"))
                .as(label + " Content-Disposition")
                .hasValueSatisfying(v -> assertThat(v).contains(expectedFilename));
        assertThat(response.headers().firstValue("Cache-Control"))
                .as(label + " Cache-Control")
                .hasValueSatisfying(v -> assertThat(v).contains("private, no-store"));
        assertThat(response.headers().allValues("Vary"))
                .as(label + " Vary: Cookie")
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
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

        // Zero banned competitor / legacy product words.
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as(label + " must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static String location(HttpResponse<String> response) {
        return response.headers().firstValue("Location").orElseThrow();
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
                VALUES (?, ?, ?, ?, ?, 1, N'home', 1.00, N'active')
                """)
                .params(sid, schoolId, schoolYearId, gradeLevel, java.sql.Date.valueOf(LocalDate.now().minusMonths(2)))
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
                SLUG, "Maplewood District", Set.of(HOST),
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
            return sendGet(path, "text/html");
        }

        HttpResponse<String> getIcs(String path) throws Exception {
            return sendGet(path, "text/calendar");
        }

        private HttpResponse<String> sendGet(String path, String accept) throws Exception {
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

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        EnrollmentDomainConfig.class,
        StudentScopeService.class,
        PortalsDomainConfig.class,
        PortalChromeLoader.class,
        ConferenceDomainConfig.class,
        StaffConferenceController.class,
        PortalConferenceController.class,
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
    }
}
