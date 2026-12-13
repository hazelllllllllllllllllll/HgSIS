package org.hydrogen.web.students;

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
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.awaitility.Awaitility;
import org.hydrogen.core.state.MichiganStateCompliancePack;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.enrollment.EnrollmentRequest;
import org.hydrogen.domain.enrollment.EnrollmentService;
import org.hydrogen.domain.enrollment.GuardianInput;
import org.hydrogen.domain.enrollment.GuardianService;
import org.hydrogen.domain.enrollment.LinkInput;
import org.hydrogen.domain.enrollment.NewStudent;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.student.SmokeStudentRepository;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.smoke.SmokeStudentController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * The student screens end to end: the real web stack (Spring MVC, the compiled JTE templates, the district
 * routing filter, the FERPA access log) against a real SQL Server 2022 holding two districts.
 *
 * <p>The walking-skeleton {@code SmokeStudentController} is in the same application on purpose: the full
 * profile is at {@code /students/{id}/record} so the two never claim one address.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ActiveProfiles("conformance") // SmokeStudentController is registered only under this profile
@SpringBootTest(
        classes = StudentsControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off"})
class StudentsControllerTest {

    private static String DB_A;
    private static String DB_B;
    private static TenantPoolManager testPools;
    private static final long REGISTRAR = 1;
    private static final long CLERK = 2;
    private static final long SCHOOL_A_REGISTRAR = 3;
    private static final long TEACHER = 4;
    private static final LocalDate ENTRY = LocalDate.of(2026, 9, 2);
    private static final String BLUR_COOKIE = "hydrogen_privacy_blur=1";

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    private static DriverManagerDataSource dsA;
    private static StudentService students;
    private static EnrollmentService enrollments;
    private static GuardianService guardians;
    private static long schoolA;
    private static long schoolB;
    private static long uniqueCounter = 1;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        DB_A = SharedSqlServer.createDatabase("students_a");
        DB_B = SharedSqlServer.createDatabase("students_b");
        new HydrogenMigrator().migrateAllDistricts(List.of(district("district-a", DB_A), district("district-b", DB_B)), 2);
        for (String db : List.of(DB_A, DB_B)) {
            execute(db, """
                    INSERT INTO dbo.districts (slug, name) VALUES (N'x', N'X');
                    INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);
                    INSERT INTO dbo.users (email, display_name) VALUES
                        (N'registrar@x.test', N'Ms. Alvarez'),
                        (N'clerk@x.test', N'Mr. Chen'),
                        (N'schoola.reg@x.test', N'Sam SchoolA'),
                        (N'teacher@x.test', N'Terry Teacher');
                    INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                        SELECT 1, id, NULL FROM dbo.roles WHERE role_key = N'district_admin';
                    INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                        SELECT 2, id, NULL FROM dbo.roles WHERE role_key = N'district_admin';
                    """);
        }
        execute(DB_A, """
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Canton High'), (1, N'Ford Career Center');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 3, r.id, s.id FROM dbo.roles r, dbo.schools s
                    WHERE r.role_key = N'registrar' AND s.name = N'Canton High';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 4, r.id, s.id FROM dbo.roles r, dbo.schools s
                    WHERE r.role_key = N'teacher' AND s.name = N'Canton High';
                """);
        execute(DB_B, "INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Birchwood Middle School');");
        dsA = new DriverManagerDataSource(jdbcUrl(DB_A), SharedSqlServer.username(), SharedSqlServer.password());
        AppLockService locks = new AppLockService();
        MichiganStateCompliancePack pack = new MichiganStateCompliancePack();
        enrollments = new EnrollmentService(pack, locks);
        students = new StudentService(pack, locks, enrollments);
        guardians = new GuardianService();
        schoolA = Long.parseLong(scalar(DB_A, "SELECT id FROM dbo.schools WHERE name = N'Canton High'"));
        schoolB = Long.parseLong(scalar(DB_A, "SELECT id FROM dbo.schools WHERE name = N'Ford Career Center'"));
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(DB_A);
        SharedSqlServer.dropDatabaseQuietly(DB_B);
    }

    // ---- routes ---------------------------------------------------------------------------------------

    @Test
    void everyStudentRouteIsAuditedAndTheFullProfileSitsBesideTheWalkingSkeletonPage() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        List<String> routes = handlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPathPatternsCondition().getPatternValues().stream())
                .toList();
        assertThat(routes).contains("/students", "/students/new", "/students/{id}/record", "/students/{id}/edit",
                "/students/{id}/guardians", "/students/{id}/enrollments", "/students/{id}/history", "/quick-jump",
                "/students/{id}"); // the walking-skeleton page is still there, unambiguous
    }

    @Test
    void theWalkingSkeletonPageAndTheFullRecordAreBothServedForTheSameStudent() throws Exception {
        long id = student("Both", "Pages", "10", schoolA);

        assertThat(get("district-a.test", "/students/" + id, null, null).statusCode()).isEqualTo(200);
        HttpResponse<String> record = get("district-a.test", "/students/" + id + "/record", null, REGISTRAR);
        assertThat(record.statusCode()).isEqualTo(200);
        assertThat(record.body()).contains("Pages").contains("data-b3c-shell");
    }

    // ---- the shell, headers, blur -------------------------------------------------------------------

    @Test
    void everyStudentPageIsPrivateNoStoreVaryCookieAndInTheWorkstationShell() throws Exception {
        long id = student("Shell", "Check", "10", schoolA);

        for (String path : List.of("/students", "/students/new", "/students/" + id + "/record", "/students/" + id + "/edit",
                "/students/" + id + "/guardians", "/students/" + id + "/enrollments", "/students/" + id + "/history")) {
            HttpResponse<String> response = get("district-a.test", path, null, REGISTRAR);
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            assertThat(response.headers().firstValue("Cache-Control")).as(path).hasValue("private, no-store");
            assertThat(response.headers().allValues("Vary")).as(path).anyMatch(v -> v.contains("Cookie"));
            String html = response.body();
            assertThat(html).as(path).contains("data-b3c-shell").contains("data-b3c-tabstrip").contains("data-b3c-tree")
                    .contains("data-b3c-actions").contains("data-quick-jump").contains("<main");
            assertThat(html).as(path).contains("/css/students.css");
        }
    }

    @Test
    void thePrivacyBlurCookieBlursEveryStudentPageOnTheServerAndNamesAreMarked() throws Exception {
        long id = student("Blur", "Quillfeather", "11", schoolA);
        guardians.add(dsA, REGISTRAR, id, GuardianInput.builder("Rosa", "Quillfeather").mobile("734-555-0100").email("rosa@example.test").build(),
                new LinkInput("Mother", true, true, 1));

        for (String path : List.of("/students/" + id + "/record", "/students/" + id + "/guardians", "/students/" + id + "/enrollments",
                "/students/" + id + "/history", "/students?q=Quillfeather")) {
            String html = get("district-a.test", path, BLUR_COOKIE, REGISTRAR).body();
            assertThat(html).as(path).containsPattern("<body[^>]*class=\"[^\"]*\\bis-privacy-blurred\\b");
            assertThat(html).as(path).containsPattern("data-pii-blur[^>]*>[^<]*Quillfeather");
        }
        String guardiansHtml = get("district-a.test", "/students/" + id + "/guardians", null, REGISTRAR).body();
        assertThat(guardiansHtml).containsPattern("data-pii-blur[^>]*>[^<]*734-555-0100");
        assertThat(guardiansHtml).containsPattern("data-pii-blur[^>]*>[^<]*rosa@example\\.test");
        assertThat(get("district-a.test", "/students/" + id + "/record", null, REGISTRAR).body())
                .doesNotContain("is-privacy-blurred\"");
    }

    @Test
    void valuesFromTheDatabaseAreEscapedOnEveryPage() throws Exception {
        long id = students.create(dsA, REGISTRAR, NewStudent.builder("<script>alert(1)</script>", "O'Brien & Sons", LocalDate.of(2011, 1, 1))
                .school(schoolA).grade("09").entry(ENTRY).sisId("XSS-1").build(), true).studentId();
        guardians.add(dsA, REGISTRAR, id, GuardianInput.builder("<img src=x>", "Evil").build(), new LinkInput("Aunt", false, false, null));

        for (String path : List.of("/students?q=Brien", "/students/" + id + "/record", "/students/" + id + "/guardians",
                "/students/" + id + "/history", "/students/" + id + "/enrollments")) {
            String html = get("district-a.test", path, null, REGISTRAR).body();
            assertThat(html).as(path).doesNotContain("<script>alert(1)</script>").doesNotContain("<img src=x>");
        }
        assertThat(get("district-a.test", "/students/" + id + "/record", null, REGISTRAR).body())
                .contains("&lt;script&gt;alert(1)&lt;/script&gt;").contains("O'Brien &amp; Sons");
    }

    // ---- list and search -------------------------------------------------------------------------------

    @Test
    void theListSearchesByNameAndByStructuredFiltersAndSaysWhatItDidNotUnderstand() throws Exception {
        String last = "Listy" + uniqueCounter++;
        long ten = student("Tia", last, "10", schoolA);
        long eleven = student("Tom", last, "11", schoolB);

        String all = get("district-a.test", "/students?q=" + last, null, REGISTRAR).body();
        assertThat(all).contains("Tia").contains("Tom");
        assertThat(get("district-a.test", "/students?q=" + enc(last + " grade=10"), null, REGISTRAR).body())
                .contains("Tia").doesNotContain("Tom");
        assertThat(get("district-a.test", "/students?q=" + enc(last + ";school=ford"), null, REGISTRAR).body())
                .contains("Tom").doesNotContain("Tia");
        String ignored = get("district-a.test", "/students?q=" + enc(last + " ell=yes"), null, REGISTRAR).body();
        assertThat(ignored).contains("Not understood").contains("ell=yes");
        // Results link to the record, carrying the search so Prev and Next step through it.
        assertThat(all).contains("/students/" + ten + "/record?q=" + enc(last));
        assertThat(all).contains("/students/" + eleven + "/record?q=" + enc(last));
        // A search that finds nobody says so.
        assertThat(get("district-a.test", "/students?q=zzz-nobody-here", null, REGISTRAR).body()).contains("No students match");
    }

    @Test
    void withdrawnStudentsAreListedOnlyWhenAskedFor() throws Exception {
        String last = "Gone" + uniqueCounter++;
        long id = student("Wen", last, "10", schoolA);
        long enrollment = openEnrollment(id);
        enrollments.withdraw(dsA, REGISTRAR, enrollment, new org.hydrogen.domain.enrollment.WithdrawRequest(ENTRY.plusDays(30), "08"));

        assertThat(get("district-a.test", "/students?q=" + last, null, REGISTRAR).body()).contains("No students match");
        assertThat(get("district-a.test", "/students?q=" + enc(last + " status=withdrawn"), null, REGISTRAR).body()).contains("Wen");
    }

    // ---- prev and next ---------------------------------------------------------------------------------

    @Test
    void prevAndNextStepThroughTheSearchAndStayOnTheSameTab() throws Exception {
        String last = "Stepper" + uniqueCounter++;
        long a = student("Aaron", last, "10", schoolA);
        long b = student("Bella", last, "10", schoolA);
        long c = student("Cora", last, "10", schoolA);
        String q = enc(last);

        for (String tab : List.of("record", "guardians", "enrollments", "history")) {
            String html = get("district-a.test", "/students/" + b + "/" + tab + "?q=" + q, null, REGISTRAR).body();
            assertThat(html).as(tab).contains("href=\"/students/" + a + "/" + tab + "?q=" + q + "\"");
            assertThat(html).as(tab).contains("href=\"/students/" + c + "/" + tab + "?q=" + q + "\"");
            assertThat(html).as(tab).contains("Student <b>2</b> of <b>3</b>");
        }
        // The first and last have a disabled step, not a link.
        assertThat(get("district-a.test", "/students/" + a + "/record?q=" + q, null, REGISTRAR).body())
                .containsPattern("<span class=\"b3c-step\" aria-disabled=\"true\">‹ Prev</span>");
        // Another search, in another browser tab, is not disturbed: the search is in the address, not the session.
        String other = get("district-a.test", "/students/" + b + "/record?q=" + enc("Bella " + last), null, REGISTRAR).body();
        assertThat(other).contains("Student <b>1</b> of <b>1</b>");
    }

    @Test
    void aStudentOpenedWithoutASearchStepsThroughTheActiveStudentsAndTheLinksCarryNoSearch() throws Exception {
        long id = student("Solo", "Opened" + uniqueCounter++, "10", schoolA);

        String html = get("district-a.test", "/students/" + id + "/record", null, REGISTRAR).body();

        assertThat(html).contains("Student <b>").contains("rel=\"prev\"");
        assertThat(html).containsPattern("href=\"/students/\\d+/record\" rel=\"prev\"");
        assertThat(html).doesNotContain("?q=");
    }

    // ---- create ----------------------------------------------------------------------------------------

    @Test
    void creatingNeedsASignedInUserAndIsRefusedWithoutOneBeforeAnythingIsWritten() throws Exception {
        long before = count(DB_A, "SELECT COUNT(*) FROM dbo.students");

        HttpResponse<String> response = post("district-a.test", "/students", createForm("Nobody", "Signedin", "09"), null);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.students")).isEqualTo(before);
    }

    @Test
    void aValidFormCreatesTheStudentAndGoesToTheirRecordWithANotice() throws Exception {
        HttpResponse<String> response = post("district-a.test", "/students", createForm("Nina", "Newcomer" + uniqueCounter++, "09"), REGISTRAR);

        assertThat(response.statusCode()).isEqualTo(303);
        String location = response.headers().firstValue("Location").orElseThrow();
        assertThat(location).matches("/students/\\d+/record\\?notice=created");
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");

        HttpResponse<String> record = get("district-a.test", location, null, REGISTRAR);
        assertThat(record.body()).contains("Nina").contains("Student created");
        long id = Long.parseLong(location.split("/")[2]);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'students' AND record_id = " + id
                + " AND actor_user_id = " + REGISTRAR)).isGreaterThan(0);
    }

    @Test
    void aFormWithProblemsComesBackWith422TheProblemsAndTheValuesTyped() throws Exception {
        Map<String, String> form = createForm("Keeps", "", "09");
        form.put("stateStudentId", "12345");

        HttpResponse<String> response = post("district-a.test", "/students", form, REGISTRAR);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("This was not saved").contains("Enter the last name").contains("exactly 10 digits");
        assertThat(response.body()).contains("value=\"Keeps\"").contains("value=\"12345\"");
    }

    @Test
    void aPossibleDuplicateIsShownAndSavedOnlyAfterTheUserConfirms() throws Exception {
        String last = "Dupe" + uniqueCounter++;
        long original = students.create(dsA, REGISTRAR, NewStudent.builder("José", last, LocalDate.of(2012, 2, 2))
                .school(schoolA).grade("09").entry(ENTRY).build(), true).studentId();
        Map<String, String> form = createForm("jose", last.toUpperCase(Locale.ROOT), "09");
        form.put("birthDate", "2012-02-02");

        HttpResponse<String> warned = post("district-a.test", "/students", form, REGISTRAR);
        assertThat(warned.statusCode()).isEqualTo(422);
        assertThat(warned.body()).contains("may be a student who is already on file").contains("/students/" + original + "/record")
                .contains("This is a different student");

        form.put("confirmNotDuplicate", "yes");
        HttpResponse<String> saved = post("district-a.test", "/students", form, REGISTRAR);
        assertThat(saved.statusCode()).isEqualTo(303);
    }

    @Test
    void aStateIdAlreadyOnAnotherStudentCannotBeConfirmedAway() throws Exception {
        String stateId = "98" + String.format("%08d", uniqueCounter++);
        students.create(dsA, REGISTRAR, NewStudent.builder("Holder", "OfId" + uniqueCounter, LocalDate.of(2012, 3, 3))
                .school(schoolA).grade("09").entry(ENTRY).stateStudentId(stateId).build(), true);
        Map<String, String> form = createForm("Other", "Person" + uniqueCounter++, "09");
        form.put("stateStudentId", stateId);
        form.put("confirmNotDuplicate", "yes");

        HttpResponse<String> response = post("district-a.test", "/students", form, REGISTRAR);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("cannot be saved as a new student").doesNotContain("This is a different student");
    }

    // ---- edit and history ------------------------------------------------------------------------------

    @Test
    void anEditChangesTheStudentAndTheHistoryNamesWhoDidIt() throws Exception {
        long id = student("Edit", "Before" + uniqueCounter++, "10", schoolA);
        Map<String, String> form = new java.util.LinkedHashMap<>();
        form.put("firstName", "Edited");
        form.put("lastName", "Afterward" + uniqueCounter++);
        form.put("sisId", scalar(DB_A, "SELECT sis_id FROM dbo.students WHERE id = " + id));
        form.put("gender", "F");

        HttpResponse<String> response = post("district-a.test", "/students/" + id + "/edit", form, CLERK);

        assertThat(response.statusCode()).isEqualTo(303);
        assertThat(get("district-a.test", "/students/" + id + "/record", null, REGISTRAR).body()).contains("Edited").contains("Afterward");
        String history = get("district-a.test", "/students/" + id + "/history", null, REGISTRAR).body();
        assertThat(history).contains("Mr. Chen").contains("Last name").contains("First name").contains("→");
    }

    @Test
    void anEditThatBreaksARuleIsRefusedWithTheFormAndNothingChanges() throws Exception {
        long id = student("Edit", "Refused" + uniqueCounter++, "10", schoolA);
        Map<String, String> form = new java.util.LinkedHashMap<>();
        form.put("firstName", "Changed");
        form.put("lastName", "Name");
        form.put("sisId", scalar(DB_A, "SELECT sis_id FROM dbo.students WHERE id = " + id));
        form.put("stateStudentId", "abc");

        HttpResponse<String> response = post("district-a.test", "/students/" + id + "/edit", form, CLERK);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("exactly 10 digits");
        assertThat(scalar(DB_A, "SELECT first_name FROM dbo.students WHERE id = " + id)).isEqualTo("Edit");
        assertThat(post("district-a.test", "/students/" + id + "/edit", form, null).statusCode()).isEqualTo(401);
    }

    @Test
    void theEditFormIsPrefilledAndTheHistoryPagesOlderChanges() throws Exception {
        long id = student("Page", "History" + uniqueCounter++, "10", schoolA);
        for (int i = 0; i < 25; i++) {
            Map<String, String> form = new java.util.LinkedHashMap<>();
            form.put("firstName", "Page" + i);
            form.put("lastName", scalar(DB_A, "SELECT last_name FROM dbo.students WHERE id = " + id));
            form.put("sisId", scalar(DB_A, "SELECT sis_id FROM dbo.students WHERE id = " + id));
            assertThat(post("district-a.test", "/students/" + id + "/edit", form, REGISTRAR).statusCode()).isEqualTo(303);
        }
        assertThat(get("district-a.test", "/students/" + id + "/edit", null, REGISTRAR).body()).contains("value=\"Page24\"");

        String first = get("district-a.test", "/students/" + id + "/history", null, REGISTRAR).body();
        Matcher older = Pattern.compile("href=\"([^\"]*before=\\d+)\" rel=\"next\"").matcher(first);
        assertThat(older.find()).as("an Older changes link").isTrue();
        String second = get("district-a.test", older.group(1).replace("&amp;", "&"), null, REGISTRAR).body();
        assertThat(second).contains("Back to the newest").contains("Added student");
    }

    // ---- guardians, contacts, household ---------------------------------------------------------------

    @Test
    void guardiansAreAddedEditedAndEndedAndTheLinkOfAnotherStudentIsNotFound() throws Exception {
        long id = student("Fam", "Ily" + uniqueCounter++, "08", schoolA);
        long other = student("Other", "Kid" + uniqueCounter++, "08", schoolA);
        Map<String, String> add = new java.util.LinkedHashMap<>();
        add.put("firstName", "Rosa");
        add.put("lastName", "Guardiana");
        add.put("phoneMobile", "734-555-0188");
        add.put("relationship", "Mother");
        add.put("educationalRights", "yes");
        add.put("emergencyPriority", "1");
        add.put("livesWith", "on");

        assertThat(post("district-a.test", "/students/" + id + "/guardians", add, null).statusCode()).isEqualTo(401);
        HttpResponse<String> added = post("district-a.test", "/students/" + id + "/guardians", add, REGISTRAR);
        assertThat(added.statusCode()).isEqualTo(303);
        String page = get("district-a.test", "/students/" + id + "/guardians", null, REGISTRAR).body();
        assertThat(page).contains("Guardiana, Rosa").contains("734-555-0188").contains("Mother");
        long link = Long.parseLong(scalar(DB_A, "SELECT id FROM dbo.student_guardians WHERE student_id = " + id));

        // Edit.
        assertThat(get("district-a.test", "/students/" + id + "/guardians?edit=" + link, null, REGISTRAR).body()).contains("Edit Guardian").contains("value=\"Rosa\"");
        add.put("phoneMobile", "734-555-0199");
        assertThat(post("district-a.test", "/students/" + id + "/guardians/" + link, add, CLERK).statusCode()).isEqualTo(303);
        assertThat(get("district-a.test", "/students/" + id + "/history", null, REGISTRAR).body()).contains("734-555-0188").contains("734-555-0199").contains("Mr. Chen");

        // Another student's address cannot reach this link.
        assertThat(post("district-a.test", "/students/" + other + "/guardians/" + link, add, CLERK).statusCode()).isEqualTo(404);
        assertThat(post("district-a.test", "/students/" + other + "/guardians/" + link + "/end", Map.of("reason", "x"), CLERK).statusCode()).isEqualTo(404);
        assertThat(get("district-a.test", "/students/" + other + "/guardians?edit=" + link, null, REGISTRAR).statusCode()).isEqualTo(404);

        // End: a reason is required, and the link stays listed.
        HttpResponse<String> noReason = post("district-a.test", "/students/" + id + "/guardians/" + link + "/end", Map.of("reason", " "), REGISTRAR);
        assertThat(noReason.statusCode()).isEqualTo(422);
        assertThat(noReason.body()).contains("Say why the link is ending");
        assertThat(post("district-a.test", "/students/" + id + "/guardians/" + link + "/end", Map.of("reason", "Moved away"), REGISTRAR).statusCode()).isEqualTo(303);
        String after = get("district-a.test", "/students/" + id + "/guardians", null, REGISTRAR).body();
        assertThat(after).contains("Past Contacts").contains("Moved away");
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.student_guardians WHERE id = " + link)).isEqualTo(1);
    }

    @Test
    void emergencyContactsAreAddedAndRemovedAndAnotherStudentsContactIsNotFound() throws Exception {
        long id = student("Emer", "Gent" + uniqueCounter++, "08", schoolA);
        long other = student("Emer", "Other" + uniqueCounter++, "08", schoolA);
        Map<String, String> form = new java.util.LinkedHashMap<>();
        form.put("firstName", "Lou");
        form.put("lastName", "Neighbor");
        form.put("phonePrimary", "734-555-0123");
        form.put("priority", "2");

        assertThat(post("district-a.test", "/students/" + id + "/emergency-contacts", form, REGISTRAR).statusCode()).isEqualTo(303);
        assertThat(get("district-a.test", "/students/" + id + "/guardians", null, REGISTRAR).body()).contains("Neighbor, Lou").contains("734-555-0123");
        long contact = Long.parseLong(scalar(DB_A, "SELECT id FROM dbo.emergency_contacts WHERE student_id = " + id));
        assertThat(post("district-a.test", "/students/" + other + "/emergency-contacts/" + contact + "/remove", Map.of(), REGISTRAR).statusCode()).isEqualTo(404);
        assertThat(post("district-a.test", "/students/" + id + "/emergency-contacts", Map.of("firstName", "", "lastName", "", "phonePrimary", ""), REGISTRAR).statusCode()).isEqualTo(422);

        assertThat(post("district-a.test", "/students/" + id + "/emergency-contacts/" + contact + "/remove", Map.of(), REGISTRAR).statusCode()).isEqualTo(303);
        assertThat(get("district-a.test", "/students/" + id + "/guardians", null, REGISTRAR).body()).doesNotContain("Neighbor, Lou");
        assertThat(get("district-a.test", "/students/" + id + "/history", null, REGISTRAR).body()).contains("Removed emergency contact");
    }

    @Test
    void aHouseholdIsCreatedAndItsAddressEditedForEveryoneAndAnotherStudentsHouseholdIsNotFound() throws Exception {
        long id = student("Home", "Owner" + uniqueCounter++, "08", schoolA);
        long other = student("Home", "Stranger" + uniqueCounter++, "08", schoolA);
        Map<String, String> address = new java.util.LinkedHashMap<>();
        address.put("street1", "12 Elm St");
        address.put("city", "Canton");
        address.put("stateCode", "MI");
        address.put("postalCode", "48187");

        assertThat(post("district-a.test", "/students/" + id + "/household", address, REGISTRAR).statusCode()).isEqualTo(303);
        assertThat(get("district-a.test", "/students/" + id + "/guardians", null, REGISTRAR).body()).contains("12 Elm St").contains("Needs verifying");
        long household = Long.parseLong(scalar(DB_A, "SELECT household_id FROM dbo.household_members WHERE student_id = " + id));

        address.put("street1", "98 Oak Ave");
        assertThat(post("district-a.test", "/students/" + id + "/household/" + household, address, CLERK).statusCode()).isEqualTo(303);
        assertThat(get("district-a.test", "/students/" + id + "/guardians", null, REGISTRAR).body()).contains("98 Oak Ave");
        assertThat(post("district-a.test", "/students/" + other + "/household/" + household, address, CLERK).statusCode()).isEqualTo(404);
        Map<String, String> bad = new java.util.LinkedHashMap<>(address);
        bad.put("street1", "");
        assertThat(post("district-a.test", "/students/" + id + "/household/" + household, bad, CLERK).statusCode()).isEqualTo(422);
    }

    // ---- enrollments -------------------------------------------------------------------------------------

    @Test
    void anEnrollmentOverFullTimeIsRefusedWithAFriendlyMessageAndAValidOneIsAdded() throws Exception {
        long id = student("Fte", "Split" + uniqueCounter++, "10", schoolA);
        Map<String, String> form = new java.util.LinkedHashMap<>();
        form.put("schoolId", Long.toString(schoolB));
        form.put("gradeLevel", "10");
        form.put("startDate", ENTRY.toString());
        form.put("fte", "0.60");
        form.put("role", "center_program");

        assertThat(post("district-a.test", "/students/" + id + "/enrollments", form, null).statusCode()).isEqualTo(401);
        HttpResponse<String> refused = post("district-a.test", "/students/" + id + "/enrollments", form, REGISTRAR);
        assertThat(refused.statusCode()).isEqualTo(422);
        assertThat(refused.body()).contains("1.60").contains("The most allowed is 1.00");
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.enrollments WHERE student_id = " + id)).isEqualTo(1);

        long enrollment = openEnrollment(id);
        Map<String, String> half = new java.util.LinkedHashMap<>();
        half.put("gradeLevel", "10");
        half.put("fte", "0.40");
        half.put("role", "home");
        assertThat(post("district-a.test", "/students/" + id + "/enrollments/" + enrollment, half, REGISTRAR).statusCode()).isEqualTo(303);
        form.put("fte", "0.60");
        assertThat(post("district-a.test", "/students/" + id + "/enrollments", form, REGISTRAR).statusCode()).isEqualTo(303);
        assertThat(get("district-a.test", "/students/" + id + "/enrollments", null, REGISTRAR).body())
                .contains("Ford Career Center").contains("0.40").contains("0.60").contains("This does not change class schedules");
    }

    @Test
    void aTransferThenAWithdrawalClosesTheRowsWithExitCodesAndTheStudentStaysOnRecord() throws Exception {
        long id = student("Move", "Along" + uniqueCounter++, "10", schoolA);
        long enrollment = openEnrollment(id);
        Map<String, String> transfer = new java.util.LinkedHashMap<>();
        transfer.put("schoolId", Long.toString(schoolB));
        transfer.put("date", ENTRY.plusDays(40).toString());
        transfer.put("exitCode", "08");

        Map<String, String> noExit = new java.util.LinkedHashMap<>(transfer);
        noExit.remove("exitCode");
        HttpResponse<String> refused = post("district-a.test", "/students/" + id + "/enrollments/" + enrollment + "/transfer", noExit, REGISTRAR);
        assertThat(refused.statusCode()).isEqualTo(422);
        assertThat(refused.body()).contains("Choose the exit code");

        assertThat(post("district-a.test", "/students/" + id + "/enrollments/" + enrollment + "/transfer", transfer, REGISTRAR).statusCode()).isEqualTo(303);
        assertThat(get("district-a.test", "/students/" + id + "/enrollments", null, REGISTRAR).body()).contains("(exit 08)").contains("Ford Career Center");
        long moved = openEnrollment(id);
        assertThat(moved).isNotEqualTo(enrollment);

        Map<String, String> withdraw = new java.util.LinkedHashMap<>();
        withdraw.put("date", ENTRY.plusDays(90).toString());
        withdraw.put("exitCode", "08");
        assertThat(post("district-a.test", "/students/" + id + "/enrollments/" + moved + "/withdraw", withdraw, REGISTRAR).statusCode()).isEqualTo(303);
        assertThat(count(DB_A, "SELECT COUNT(*) FROM dbo.students WHERE id = " + id)).isEqualTo(1);
        assertThat(scalar(DB_A, "SELECT status FROM dbo.students WHERE id = " + id)).isEqualTo("withdrawn");
        assertThat(get("district-a.test", "/students/" + id + "/record", null, REGISTRAR).body()).contains("no open enrollment").contains("Withdrawn");
    }

    @Test
    void anotherStudentsEnrollmentIsNotFoundOnThisStudentsAddress() throws Exception {
        long a = student("Idor", "A" + uniqueCounter++, "10", schoolA);
        long b = student("Idor", "B" + uniqueCounter++, "10", schoolA);
        long enrollmentOfB = openEnrollment(b);
        Map<String, String> withdraw = Map.of("date", ENTRY.plusDays(5).toString(), "exitCode", "08");

        assertThat(post("district-a.test", "/students/" + a + "/enrollments/" + enrollmentOfB + "/withdraw", withdraw, REGISTRAR).statusCode()).isEqualTo(404);
        assertThat(post("district-a.test", "/students/" + a + "/enrollments/" + enrollmentOfB + "/transfer", withdraw, REGISTRAR).statusCode()).isEqualTo(404);
        assertThat(post("district-a.test", "/students/" + a + "/enrollments/" + enrollmentOfB, withdraw, REGISTRAR).statusCode()).isEqualTo(404);
        assertThat(scalar(DB_A, "SELECT CAST(end_date AS NVARCHAR(10)) FROM dbo.enrollments WHERE id = " + enrollmentOfB)).isNull();
    }

    // ---- Quick Jump ------------------------------------------------------------------------------------------

    @Test
    void quickJumpGoesToTheOneMatchAndToTheListOtherwiseAndNeverOffSite() throws Exception {
        String last = "Jumpy" + uniqueCounter++;
        long id = student("Solo", last, "10", schoolA);
        String sisId = scalar(DB_A, "SELECT sis_id FROM dbo.students WHERE id = " + id);

        assertThat(location("/quick-jump?q=" + enc(sisId))).isEqualTo("/students/" + id + "/record");
        assertThat(location("/quick-jump?q=" + enc(last))).isEqualTo("/students/" + id + "/record");
        assertThat(location("/quick-jump?q=" + enc("quick lookup"))).isEqualTo("/students");
        assertThat(location("/quick-jump?q=" + enc("quick admit"))).isEqualTo("/students/new");
        assertThat(location("/quick-jump?q=" + enc("grade=10"))).isEqualTo("/students?q=grade%3D10");
        assertThat(location("/quick-jump?q=" + enc("https://evil.example/x"))).startsWith("/students?q=");
        assertThat(location("/quick-jump?q=" + enc("//evil.example"))).startsWith("/");
        assertThat(location("/quick-jump")).isEqualTo("/students");
        HttpResponse<String> response = get("district-a.test", "/quick-jump?q=x", null, REGISTRAR);
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
    }

    @Test
    void theQuickJumpBoxSubmitsToTheServerAndEncodesWhatWasTyped() throws Exception {
        String js = get("district-a.test", "/js/hydrogen_shell.js", null, null).body();

        assertThat(js).contains("/quick-jump?q=").contains("encodeURIComponent");
        assertThat(js).doesNotContain("http://").doesNotContain("https://");
    }

    // ---- StudentScope enforcement ---------------------------------------------------------------------------

    @Test
    void aSchoolScopedRegistrarOnlySeesAndEditsTheirOwnSchoolsStudents() throws Exception {
        String last = "Scoped" + uniqueCounter++;
        long inA = student("Alice", last, "10", schoolA);
        long inB = student("Bob", last, "10", schoolB);
        String sisB = scalar(DB_A, "SELECT sis_id FROM dbo.students WHERE id = " + inB);
        guardians.add(dsA, REGISTRAR, inB, GuardianInput.builder("Secret", "GuardianB" + uniqueCounter).mobile("734-555-9999").build(),
                new LinkInput("Father", true, true, 1));
        long guardianB = Long.parseLong(scalar(DB_A, "SELECT guardian_id FROM dbo.student_guardians WHERE student_id = " + inB));
        post("district-a.test", "/students/" + inB + "/household", Map.of("street1", "99 Hidden Ln", "city", "Ford"), REGISTRAR);
        long householdB = Long.parseLong(scalar(DB_A, "SELECT household_id FROM dbo.household_members WHERE student_id = " + inB));

        // School A registrar sees School A student.
        assertThat(get("district-a.test", "/students/" + inA + "/record", null, SCHOOL_A_REGISTRAR).statusCode()).isEqualTo(200);
        // School A registrar gets 403 on School B student across every tab and write route (no data leaked).
        for (String path : List.of("/students/" + inB + "/record", "/students/" + inB + "/edit",
                "/students/" + inB + "/guardians", "/students/" + inB + "/enrollments", "/students/" + inB + "/history")) {
            HttpResponse<String> denied = get("district-a.test", path, null, SCHOOL_A_REGISTRAR);
            assertThat(denied.statusCode()).as(path).isEqualTo(403);
            assertThat(denied.body()).as(path).doesNotContain(last);
        }
        assertThat(post("district-a.test", "/students/" + inB + "/edit",
                Map.of("firstName", "Hacked", "lastName", last, "sisId", sisB), SCHOOL_A_REGISTRAR).statusCode()).isEqualTo(403);

        // Search and Quick Jump hide School B student from School A registrar.
        String searchHtml = get("district-a.test", "/students?q=" + enc(last), null, SCHOOL_A_REGISTRAR).body();
        assertThat(searchHtml).contains("Alice").doesNotContain("Bob");
        HttpResponse<String> jumpB = get("district-a.test", "/quick-jump?q=" + enc(sisB), null, SCHOOL_A_REGISTRAR);
        assertThat(jumpB.statusCode()).isEqualTo(303);
        assertThat(jumpB.headers().firstValue("Location")).hasValueSatisfying(loc -> assertThat(loc).doesNotContain("/students/" + inB));

        // Guardian search and linkExisting / household move cannot reach School B records.
        String guardianFind = get("district-a.test", "/students/" + inA + "/guardians?find=GuardianB", null, SCHOOL_A_REGISTRAR).body();
        assertThat(guardianFind).contains("No guardian on file matches").doesNotContain("734-555-9999").doesNotContain("Secret");
        assertThat(post("district-a.test", "/students/" + inA + "/guardians",
                Map.of("guardianId", Long.toString(guardianB), "relationship", "Father"), SCHOOL_A_REGISTRAR).statusCode()).isEqualTo(403);
        assertThat(post("district-a.test", "/students/" + inA + "/household",
                Map.of("toHouseholdId", Long.toString(householdB)), SCHOOL_A_REGISTRAR).statusCode()).isEqualTo(403);

        // School A registrar cannot create a student at School B, and duplicate check hides School B name/DOB matches.
        Map<String, String> formInB = createForm("NewB", last, "10");
        formInB.put("schoolId", Long.toString(schoolB));
        assertThat(post("district-a.test", "/students", formInB, SCHOOL_A_REGISTRAR).statusCode()).isEqualTo(403);
        assertThat(get("district-a.test", "/students/new", null, SCHOOL_A_REGISTRAR).body())
                .contains("Canton High").doesNotContain("Ford Career Center");

        // Teacher (own_classes reach = 0 students) cannot open /students/new or any student record.
        assertThat(get("district-a.test", "/students/" + inA + "/record", null, TEACHER).statusCode()).isEqualTo(403);
        assertThat(get("district-a.test", "/students/new", null, TEACHER).statusCode()).isEqualTo(403);
        assertThat(get("district-a.test", "/students?q=" + enc(last), null, TEACHER).body()).contains("No students match");

        // Unauthenticated requests get 401 on student reads and Quick Jump too.
        assertThat(get("district-a.test", "/students", null, null).statusCode()).isEqualTo(401);
        assertThat(get("district-a.test", "/students/" + inA + "/record", null, null).statusCode()).isEqualTo(401);
        assertThat(get("district-a.test", "/quick-jump?q=" + enc(last), null, null).statusCode()).isEqualTo(401);
    }

    // ---- the access log -----------------------------------------------------------------------------------------

    @Test
    void everyStudentRequestIsInTheAccessLogOfItsOwnDistrictWithTheUserAndTheOutcome() throws Exception {
        long id = student("Logged", "Access" + uniqueCounter++, "10", schoolA);
        String path = "/students/" + id + "/guardians";
        get("district-a.test", path, null, REGISTRAR);
        post("district-a.test", path + "/9999999/end", Map.of("reason", "x"), CLERK); // not found: still logged
        post("district-a.test", "/students/" + id + "/emergency-contacts", Map.of(), null); // 401: still logged
        get("district-a.test", "/quick-jump?q=zzzlogged", null, REGISTRAR);

        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> !accessRows(DB_A, "/quick-jump").isEmpty());
        assertThat(accessRows(DB_A, path)).contains("viewed_student_guardians|200|" + REGISTRAR);
        assertThat(accessRows(DB_A, path + "/9999999/end")).contains("ended_guardian_link|404|" + CLERK);
        assertThat(accessRows(DB_A, "/students/" + id + "/emergency-contacts")).contains("added_emergency_contact|401|null");
        assertThat(accessRows(DB_A, "/quick-jump")).contains("quick_jump|303|" + REGISTRAR);
        assertThat(accessRows(DB_B, path)).isEmpty();
    }

    // ---- districts ----------------------------------------------------------------------------------------------

    @Test
    void anotherDistrictCannotSeeOrChangeThisDistrictsStudents() throws Exception {
        long id = student("Private", "ToA" + uniqueCounter++, "10", schoolA);

        for (String path : List.of("/students/" + id + "/record", "/students/" + id + "/guardians", "/students/" + id + "/enrollments", "/students/" + id + "/history")) {
            // District B has its own student numbering: id 1 may exist there, but never this person.
            HttpResponse<String> response = get("district-b.test", path, null, REGISTRAR);
            assertThat(response.body()).as(path).doesNotContain("ToA");
        }
        assertThat(post("district-b.test", "/students/" + id + "/edit", Map.of("firstName", "Hijack", "lastName", "X", "sisId", "ZZ"), REGISTRAR).statusCode())
                .isIn(404, 422);
        assertThat(scalar(DB_A, "SELECT first_name FROM dbo.students WHERE id = " + id)).isEqualTo("Private");
    }

    // ---- copy hygiene --------------------------------------------------------------------------------------------

    @Test
    void noRenderedStudentPageNamesAnotherProduct() throws Exception {
        long id = student("Hygiene", "Check" + uniqueCounter++, "10", schoolA);
        guardians.add(dsA, REGISTRAR, id, GuardianInput.builder("Gia", "Check").email("g@example.test").mobile("734-555-0100").build(), new LinkInput("Aunt", true, true, 1));
        List<String> hits = new ArrayList<>();
        for (String path : List.of("/students", "/students?q=Check", "/students/new", "/students/" + id + "/record", "/students/" + id + "/edit",
                "/students/" + id + "/guardians", "/students/" + id + "/guardians?edit=" + scalar(DB_A, "SELECT TOP 1 id FROM dbo.student_guardians WHERE student_id = " + id),
                "/students/" + id + "/enrollments", "/students/" + id + "/history", "/css/students.css")) {
            String body = get("district-a.test", path, BLUR_COOKIE, REGISTRAR).body().toLowerCase(Locale.ROOT);
            for (String word : BANNED_WORDS) {
                if (body.contains(word.toLowerCase(Locale.ROOT))) {
                    hits.add("GET " + path + " contains \"" + word + "\"");
                }
            }
        }
        assertThat(hits).as("banned product names").isEmpty();
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private static long student(String first, String last, String grade, long school) {
        return students.create(dsA, REGISTRAR, NewStudent.builder(first, last, LocalDate.of(2011, 1, 1))
                .school(school).grade(grade).entry(ENTRY).build(), true).studentId();
    }

    private static long openEnrollment(long studentId) throws SQLException {
        return Long.parseLong(scalar(DB_A, "SELECT TOP 1 id FROM dbo.enrollments WHERE student_id = " + studentId + " AND end_date IS NULL ORDER BY id DESC"));
    }

    private static Map<String, String> createForm(String first, String last, String grade) {
        Map<String, String> form = new java.util.LinkedHashMap<>();
        form.put("firstName", first);
        form.put("lastName", last);
        form.put("birthDate", "2013-04-05");
        form.put("schoolId", Long.toString(schoolA));
        form.put("gradeLevel", grade);
        form.put("entryDate", ENTRY.toString());
        form.put("fte", "1.00");
        form.put("role", "home");
        return form;
    }

    private String location(String path) throws Exception {
        HttpResponse<String> response = get("district-a.test", path, null, REGISTRAR);
        assertThat(response.statusCode()).as(path).isEqualTo(303);
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private HttpResponse<String> get(String host, String pathAndQuery, String cookie, Long user) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
                .header("X-Forwarded-Host", host)
                .header("Accept", "text/html");
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        if (user != null) {
            request.header("X-Test-User", user.toString());
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String host, String path, Map<String, String> form, Long user) throws Exception {
        StringBuilder body = new StringBuilder();
        form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&").append(enc(k)).append('=').append(enc(v)));
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", host)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (user != null) {
            request.header("X-Test-User", user.toString());
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> accessRows(String database, String path) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                var statement = connection.prepareStatement("SELECT action, http_status, user_id FROM dbo.access_log_entries WHERE path = ?")) {
            statement.setString(1, path);
            List<String> rows = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(result.getString(1) + "|" + result.getInt(2) + "|" + result.getString(3));
                }
            }
            return rows;
        }
    }

    private static long count(String database, String sql) throws SQLException {
        return Long.parseLong(scalar(database, sql));
    }

    private static String scalar(String database, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getString(1) : null;
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        String url = database == null ? SharedSqlServer.serverJdbcUrl() : jdbcUrl(database);
        try (Connection connection = DriverManager.getConnection(url, SharedSqlServer.username(), SharedSqlServer.password());
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"), jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    // ---- the application under test --------------------------------------------------------------------------------

    /**
     * Names the signed-in user from a test header, as the real sign-in layer will by setting the request
     * attribute the access log and the controllers read. No header means nobody is signed in.
     */
    static class TestUserFilter extends OncePerRequestFilter {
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
    @Import({SmokeStudentController.class, SmokeStudentRepository.class, PrivacyBlurController.class, PrivacyBlurFilter.class,
            AccessLogWebConfig.class, AccessLogRepository.class, EnrollmentDomainConfig.class, StudentScopeService.class,
            StudentWeb.class, StudentsController.class, StudentGuardiansController.class, StudentEnrollmentsController.class,
            QuickJumpController.class})
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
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
        @Order(Ordered.HIGHEST_PRECEDENCE + 30)
        TestUserFilter testUserFilter() {
            return new TestUserFilter();
        }
    }
}
