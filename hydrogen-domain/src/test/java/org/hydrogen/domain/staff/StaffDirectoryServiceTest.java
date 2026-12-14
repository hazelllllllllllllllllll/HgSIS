package org.hydrogen.domain.staff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.TodoEngine;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoResult;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.staff.StaffModels.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link StaffDirectoryService} and {@link StaffCredentialTodoProvider}
 * wired through {@link TodoEngine}.
 */
class StaffDirectoryServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant FIXED_NOW = Instant.parse("2026-10-15T14:00:00Z");
    private static final LocalDate FIXED_TODAY = LocalDate.ofInstant(FIXED_NOW, DETROIT);

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static TenantDescriptor tenant;
    private static StaffDirectoryService service;
    private static TodoEngine todoEngine;

    private static long schoolOneId;
    private static long schoolTwoId;
    private static long schoolYearId;
    private static long districtAdminId;
    private static long schoolOneAdminId;
    private static long teacherNoPermId;
    private static long sectionNoPicId;
    private static long sectionNoCredId;
    private static long teacherMissingPicId;
    private static long teacherMissingCredId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("staff_dir_domain");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        tenant = new TenantDescriptor(
                "staff-dom",
                "Mackinac Area Schools",
                Set.of("staff-dom.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'staff-dom', N'Mackinac Area Schools')");
        schoolOneId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Straits High School', N'02201')");
        schoolTwoId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Island Elementary', N'02202')");
        schoolYearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-07-01', '2027-06-30', 1)");
        long termId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYearId + ", N'Fall', '2026-09-01', '2027-01-20', N'S1', 1)");
        long courseMath = insert(jdbc, "INSERT INTO dbo.courses (district_id, course_code, title, credits) "
                + "VALUES (" + districtId + ", N'MTH101', N'Algebra I', 1.00)");
        long courseBio = insert(jdbc, "INSERT INTO dbo.courses (district_id, course_code, title, credits) "
                + "VALUES (" + districtId + ", N'SCI101', N'Biology', 1.00)");
        sectionNoPicId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) "
                + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolOneId + ", " + courseMath + ", N'01')");
        sectionNoCredId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) "
                + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolOneId + ", " + courseBio + ", N'02')");

        districtAdminId = createUserWithRole(jdbc, "admin@staff-dom.test", "Taylor Admin", "district_admin", null);
        schoolOneAdminId = createUserWithRole(jdbc, "principal@staff-dom.test", "Jordan Principal", "school_admin", schoolOneId);
        teacherNoPermId = createUserWithRole(jdbc, "basic-teacher@staff-dom.test", "Pat Classroom", "teacher", schoolOneId);
        teacherMissingPicId = createUserWithRole(jdbc, "nopic-teacher@staff-dom.test", "Morgan NoPic", "teacher", schoolOneId);
        teacherMissingCredId = createUserWithRole(jdbc, "nocred-teacher@staff-dom.test", "Casey NoCred", "teacher", schoolOneId);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionNoPicId, teacherMissingPicId).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionNoCredId, teacherMissingCredId).update();

        Clock fixedClock = Clock.fixed(FIXED_NOW, DETROIT);
        service = new StaffDirectoryService(new StaffAccessService(), new AppLockService(), fixedClock, DETROIT);
        todoEngine = new TodoEngine(new HomeReachService(new StudentScopeService()), "MI", fixedClock,
                StaffDirectoryServiceTest.class.getClassLoader());
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void createStaffValidatesSixDigitPicSyncsUsersStateStaffIdAndRejectsDuplicates() {
        // Invalid 5-digit PIC rejected
        ServiceResult<Long> badPic = service.createStaffMember(ds, districtAdminId, new CreateStaffCommand(
                "badpic@staff-dom.test", "Alex", null, "InvalidPic", null,
                "12345", null, null, FIXED_TODAY, "active", schoolOneId, new BigDecimal("1.00"),
                "Teacher", null, null));
        assertThat(badPic.ok()).isFalse();
        assertThat(badPic.problems()).anyMatch(p -> "pic".equals(p.field()));

        // Valid 6-digit PIC succeeds and syncs dbo.users.state_staff_id
        ServiceResult<Long> created = service.createStaffMember(ds, districtAdminId, new CreateStaffCommand(
                "elena.ortiz@staff-dom.test", "Elena", "M", "Ortiz", null,
                "445566", "EMP-4455", LocalDate.of(1987, 3, 14), LocalDate.of(2021, 8, 15),
                "active", schoolOneId, new BigDecimal("1.00"), "Physics Teacher", "517-555-0199", "302"));
        assertThat(created.ok()).isTrue();
        long elenaId = created.value();

        String syncedStateStaffId = JdbcClient.create(ds)
                .sql("SELECT state_staff_id FROM dbo.users WHERE id = ?")
                .param(elenaId).query(String.class).single();
        assertThat(syncedStateStaffId).isEqualTo("445566");

        // Duplicate PIC rejected cleanly with ServiceResult problem
        ServiceResult<Long> duplicatePic = service.createStaffMember(ds, districtAdminId, new CreateStaffCommand(
                "other@staff-dom.test", "Sam", null, "Duplicate", null,
                "445566", null, null, FIXED_TODAY, "active", schoolOneId, new BigDecimal("1.00"),
                "Teacher", null, null));
        assertThat(duplicatePic.ok()).isFalse();
        assertThat(duplicatePic.problems()).anyMatch(p -> "pic".equals(p.field()));

        // Updating PIC atomically updates both staff_profiles.pic and users.state_staff_id
        ServiceResult<Long> updated = service.updateStaffProfile(ds, districtAdminId, elenaId, new UpdateStaffProfileCommand(
                "445577", "EMP-4455", "Elena", "M", "Ortiz", null, LocalDate.of(1987, 3, 14),
                LocalDate.of(2021, 8, 15), null, "active", schoolOneId, new BigDecimal("1.00"),
                "Lead Physics Teacher", "517-555-0199", "305"));
        assertThat(updated.ok()).isTrue();
        String newStateStaffId = JdbcClient.create(ds)
                .sql("SELECT state_staff_id FROM dbo.users WHERE id = ?")
                .param(elenaId).query(String.class).single();
        assertThat(newStateStaffId).isEqualTo("445577");
    }

    @Test
    void credentialsExpiryQueriesRepFteWarningEndorsementCheckAndZeroPiiTodos() {
        // Give teacherMissingCredId a valid PIC so it flags MISSING_ACTIVE_CREDENTIAL (not MISSING_OR_INVALID_PIC)
        ServiceResult<Long> picUpdate = service.updateStaffProfile(ds, districtAdminId, teacherMissingCredId,
                new UpdateStaffProfileCommand("778899", null, "Casey", null, "NoCred", null, null,
                        FIXED_TODAY.minusYears(1), null, "active", schoolOneId, new BigDecimal("1.00"),
                        "Biology Teacher", null, "108"));
        assertThat(picUpdate.ok()).isTrue();

        // Give teacherMissingPicId an expiring active credential (30 days out) while still missing PIC
        ServiceResult<Long> cred30 = service.upsertCredential(ds, districtAdminId, teacherMissingPicId,
                new UpsertCredentialCommand(null, "MI-STD-30001", "standard_teaching",
                        FIXED_TODAY.minusYears(2), FIXED_TODAY.plusDays(30),
                        List.of("ex", "dx", "EX"), "active", "Renew before winter break"));
        assertThat(cred30.ok()).isTrue();

        // Give another staff member a credential expiring in 75 days (outside 60d, inside 90d)
        ServiceResult<Long> cred75 = service.upsertCredential(ds, districtAdminId, teacherNoPermId,
                new UpsertCredentialCommand(null, "MI-PRO-75001", "professional_teaching",
                        FIXED_TODAY.minusYears(4), FIXED_TODAY.plusDays(75),
                        List.of("BX"), "active", null));
        assertThat(cred75.ok()).isTrue();

        // 60-day vs 90-day expiring queries
        List<ExpiringCredentialAlert> within60 = service.listExpiringCredentials(ds, districtAdminId, 60, schoolOneId);
        List<ExpiringCredentialAlert> within90 = service.listExpiringCredentials(ds, districtAdminId, 90, schoolOneId);
        assertThat(within60).extracting(ExpiringCredentialAlert::credentialNumber).contains("MI-STD-30001")
                .doesNotContain("MI-PRO-75001");
        assertThat(within90).extracting(ExpiringCredentialAlert::credentialNumber)
                .contains("MI-STD-30001", "MI-PRO-75001");

        // Endorsement normalization check
        StaffDetail detail = service.loadStaffDetail(ds, districtAdminId, teacherMissingPicId, schoolYearId).orElseThrow();
        assertThat(detail.credentials()).singleElement().satisfies(c ->
                assertThat(c.endorsements()).containsExactly("EX", "DX"));

        // REP assignment FTE > 1.00 warning (0.75 + 0.50 = 1.25)
        ServiceResult<RepAssignmentSaveResult> rep1 = service.upsertRepAssignment(ds, districtAdminId, teacherMissingCredId,
                new UpsertRepAssignmentCommand(null, schoolYearId, schoolOneId, "00001", "DA", "9-12", new BigDecimal("0.75")));
        assertThat(rep1.ok()).isTrue();
        assertThat(rep1.value().fteExceedsOneWarning()).isFalse();

        ServiceResult<RepAssignmentSaveResult> rep2 = service.upsertRepAssignment(ds, districtAdminId, teacherMissingCredId,
                new UpsertRepAssignmentCommand(null, schoolYearId, schoolTwoId, "00002", "DI", "6-8", new BigDecimal("0.50")));
        assertThat(rep2.ok()).isTrue();
        assertThat(rep2.value().totalActiveFte()).isEqualByComparingTo("1.25");
        assertThat(rep2.value().fteExceedsOneWarning()).isTrue();

        // Endorsement gaps check: detects MISSING_OR_INVALID_PIC, CREDENTIAL_EXPIRING_SOON, and MISSING_ACTIVE_CREDENTIAL
        List<StaffEndorsementGap> gaps = service.evaluateEndorsementGaps(ds, districtAdminId, schoolYearId, schoolOneId);
        assertThat(gaps).anyMatch(g -> g.userId() == teacherMissingPicId
                && g.issueKind() == EndorsementIssueKind.MISSING_OR_INVALID_PIC);
        assertThat(gaps).anyMatch(g -> g.userId() == teacherMissingPicId
                && g.issueKind() == EndorsementIssueKind.CREDENTIAL_EXPIRING_SOON);
        assertThat(gaps).anyMatch(g -> g.userId() == teacherMissingCredId
                && g.issueKind() == EndorsementIssueKind.MISSING_ACTIVE_CREDENTIAL);

        // TodoEngine integration: count-only, ZERO staff PII in titles, descriptions, or keys
        TodoResult todos = todoEngine.compute(ds, tenant, districtAdminId, false);
        List<TodoItem> staffTodos = todos.items().stream()
                .filter(i -> StaffCredentialTodoProvider.hasRule(i.ruleId()))
                .toList();
        assertThat(staffTodos).extracting(TodoItem::ruleId).containsExactlyInAnyOrder(
                StaffCredentialTodoProvider.RULE_EXPIRING_CREDENTIALS,
                StaffCredentialTodoProvider.RULE_MISSING_TEACHER_PIC);
        for (TodoItem item : staffTodos) {
            assertThat(item.count()).isGreaterThanOrEqualTo(1L);
            String combined = item.key() + " " + item.title() + " " + item.description() + " " + item.href();
            assertThat(combined).doesNotContain("Morgan", "NoPic", "Casey", "NoCred", "778899", "nopic-teacher");
        }

        // Dismiss + restore via TodoEngine works
        TodoItem expiringItem = staffTodos.stream()
                .filter(i -> StaffCredentialTodoProvider.RULE_EXPIRING_CREDENTIALS.equals(i.ruleId()))
                .findFirst().orElseThrow();
        todoEngine.dismiss(ds, tenant, districtAdminId, expiringItem.key(), false);
        TodoResult afterDismiss = todoEngine.compute(ds, tenant, districtAdminId, false);
        assertThat(afterDismiss.items()).noneMatch(i -> i.key().equals(expiringItem.key()));
        assertThat(todoEngine.restoreTodo(ds, districtAdminId, expiringItem.key())).isTrue();
    }

    @Test
    void unauthorizedTeacherCannotViewOrModifyStaffDirectory() {
        assertThatThrownBy(() -> service.listStaff(ds, teacherNoPermId, StaffFilter.all()))
                .isInstanceOf(StaffAccessDeniedException.class);
        assertThatThrownBy(() -> service.updateStaffProfile(ds, schoolOneAdminId, teacherNoPermId,
                new UpdateStaffProfileCommand("999000", null, "Pat", null, "Classroom", null,
                        null, null, null, "active", schoolTwoId, new BigDecimal("1.00"), null, null, null)))
                .isInstanceOf(StaffAccessDeniedException.class);
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, schoolId).update();
        return userId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
