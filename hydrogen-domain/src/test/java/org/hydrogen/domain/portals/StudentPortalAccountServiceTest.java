package org.hydrogen.domain.portals;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.portals.StudentPortalAccountModels.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link StudentPortalAccountService} ({@code V044}):
 * <ul>
 *   <li>Single-student enable syncs {@code dbo.student_portal_accounts}, {@code dbo.users},
 *       {@code dbo.auth_identities(email_otp)}, and {@code dbo.students.custom_fields_json.portalUserId},
 *       verified end-to-end with {@link PortalAccessService#resolvePortalHome};</li>
 *   <li>Anti-cross-wiring refusals for active staff roles, {@code staff_profiles}, break-glass {@code local}
 *       accounts, guardians, and emails already assigned to another student;</li>
 *   <li>OIDC domain detection returning {@code oidc_sso} vs {@code email_otp};</li>
 *   <li>Revoke disabling {@code student_portal_accounts}, clearing {@code $.portalUserId}, deactivating
 *       student-only {@code dbo.users}, purging ops Spring Sessions keyed by {@code tenantSlug:userId}, and
 *       causing {@link PortalAccessService#resolvePortalHome} to return {@link ViewerRole#NONE};</li>
 *   <li>Bulk preview + commit skipping already-enabled and conflicted students cleanly while provisioning ready rows.</li>
 * </ul>
 */
class StudentPortalAccountServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant FIXED_NOW = Instant.parse("2026-09-15T14:00:00Z");

    private static String dbName;
    private static String opsDbName;
    private static DriverManagerDataSource ds;
    private static DriverManagerDataSource opsDs;
    private static List<OutreachSendRequest> sentEmails;
    private static StudentPortalAccountService service;
    private static PortalAccessService portalAccessService;

    private static long schoolOneId;
    private static long schoolTwoId;
    private static long districtAdminId;
    private static long schoolOneRegistrarId;
    private static long teacherNoPermId;
    private static long staffRoleUserId;
    private static long staffProfileUserId;
    private static long localBreakGlassUserId;
    private static long guardianLinkedUserId;
    private static long studentOneId;
    private static long studentTwoId;
    private static long studentOidcId;
    private static long studentInactiveId;
    private static long studentSchoolTwoId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("spa_domain");
        opsDbName = SharedSqlServer.createDatabase("spa_domain_ops");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        opsDs = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(opsDbName), SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                "spa-dom",
                "Traverse Bay Schools",
                Set.of("spa-dom.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateDistrict(tenant, ds);
        migrator.migrateOps(opsDs);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'spa-dom', N'Traverse Bay Schools')");
        schoolOneId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Bayview High', N'04411')");
        schoolTwoId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Cedar Middle', N'04412')");

        districtAdminId = createUserWithRole(jdbc, "admin@spa-dom.test", "Devon Admin", "district_admin", null);
        schoolOneRegistrarId = createUserWithRole(jdbc, "registrar@spa-dom.test", "Avery Registrar", "registrar", schoolOneId);
        teacherNoPermId = createUserWithRole(jdbc, "teacher@spa-dom.test", "Riley Teacher", "teacher", schoolOneId);
        staffRoleUserId = createUserWithRole(jdbc, "protected-staff@spa-dom.test", "Jordan Principal", "school_admin", schoolOneId);

        staffProfileUserId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'staff-profile@spa-dom.test', N'Morgan Staff', N'active')");
        jdbc.sql("INSERT INTO dbo.staff_profiles (user_id, employment_status, primary_school_id) VALUES (?, N'active', ?)")
                .params(staffProfileUserId, schoolOneId).update();

        localBreakGlassUserId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'breakglass@spa-dom.test', N'Emergency Admin', N'active')");
        jdbc.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'local', N'breakglass@spa-dom.test')")
                .param(localBreakGlassUserId).update();

        guardianLinkedUserId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'guardian-user@family.test', N'Priya Patel', N'active')");
        long guardianLinkedId = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                + "VALUES (" + guardianLinkedUserId + ", N'Priya', N'Patel', N'guardian-user@family.test')");
        long guardianUnlinkedId = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Hannah', N'Brenner', N'unlinked-guardian@family.test')");

        studentOneId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'SPA-1001', N'Amara', N'Patel', N'10', 2029, N'active')
                """.formatted(schoolOneId));
        studentTwoId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'SPA-1002', N'Lucas', N'Brenner', N'10', 2029, N'active')
                """.formatted(schoolOneId));
        studentOidcId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'SPA-1003', N'Nadia', N'Kowalski', N'11', 2028, N'active')
                """.formatted(schoolOneId));
        studentInactiveId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'SPA-1099', N'Withdrawn', N'Student', N'11', N'withdrawn')
                """.formatted(schoolOneId));
        studentSchoolTwoId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'SPA-2001', N'Owen', N'Brooks', N'08', 2031, N'active')
                """.formatted(schoolTwoId));

        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                + "VALUES (?, ?, N'Mother', 1, N'[]')").params(studentOneId, guardianLinkedId).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                + "VALUES (?, ?, N'Mother', 1, N'[]')").params(studentTwoId, guardianUnlinkedId).update();

        // Enabled OIDC provider managing students-sso.spa-dom.test
        jdbc.sql("""
                INSERT INTO dbo.district_oidc_configs
                    (provider, display_name, issuer_uri, client_id, client_secret_encrypted, allowed_email_domains, enabled)
                VALUES (N'google', N'Google Workspace', N'https://accounts.google.com', N'client-1', N'enc', N'students-sso.spa-dom.test', 1)
                """).update();

        sentEmails = new ArrayList<>();
        EmailOutreachSender fakeSender = req -> {
            sentEmails.add(req);
            return OutreachSendResult.success("msg-" + sentEmails.size());
        };
        service = new StudentPortalAccountService(
                new StudentPortalAccountAccessService(),
                fakeSender,
                OpsDataSourceProvider.multi(opsDs),
                new AuthIdentityRepository(),
                new AppLockService(),
                Clock.fixed(FIXED_NOW, DETROIT),
                DETROIT);
        portalAccessService = new PortalAccessService(Clock.fixed(FIXED_NOW, DETROIT), DETROIT, new WhatIfCalculator());
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(opsDbName);
    }

    @Test
    void enableSyncsPortalAccountAndCustomFieldsAndIntegratesWithPortalAccessServiceThenRevokesCleanly() {
        sentEmails.clear();

        ProvisionResult enabled = service.enableStudentLogin(
                ds, schoolOneRegistrarId, studentOneId, "SPA-1001@students.spa-dom.test", true);

        assertThat(enabled.ok()).isTrue();
        assertThat(enabled.userId()).isNotNull();
        assertThat(enabled.email()).isEqualTo("spa-1001@students.spa-dom.test");
        assertThat(enabled.authMode()).isEqualTo(StudentPortalAccountModels.AUTH_MODE_EMAIL_OTP);
        assertThat(enabled.welcomeEmailSent()).isTrue();
        assertThat(sentEmails).hasSize(1);
        assertThat(sentEmails.getFirst().destination()).isEqualTo("spa-1001@students.spa-dom.test");

        // PortalAccessService immediately resolves this user as ViewerRole.STUDENT for studentOneId
        PortalHomeView home = portalAccessService.resolvePortalHome(ds, enabled.userId());
        assertThat(home.primaryRole()).isEqualTo(ViewerRole.STUDENT);
        assertThat(home.ownStudentId()).isEqualTo(studentOneId);

        // Status query confirms enabled state and email_otp identity exists
        Optional<StudentPortalStatus> statusOpt = service.loadStudentStatus(ds, schoolOneRegistrarId, studentOneId);
        assertThat(statusOpt).isPresent();
        assertThat(statusOpt.get().enabled()).isTrue();
        assertThat(statusOpt.get().lastInviteSentAt()).isNotNull();
        assertThat(statusOpt.get().legacyCustomFieldOnly()).isFalse();

        Integer otpIdentityCount = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.auth_identities WHERE user_id = ? AND provider = N'email_otp'")
                .param(enabled.userId())
                .query(Integer.class)
                .single();
        assertThat(otpIdentityCount).isEqualTo(1);

        // Seed a simulated Spring Session row in ops DB keyed by "spa-dom:<userId>"
        String principalIndex = "spa-dom:" + enabled.userId();
        JdbcClient.create(opsDs).sql("""
                INSERT INTO dbo.spring_session
                    (primary_id, session_id, creation_time, last_access_time, max_inactive_interval, expiry_time, principal_name, district_slug)
                VALUES ('11111111-1111-1111-1111-111111111111', '22222222-2222-2222-2222-222222222222',
                        1000, 1000, 1800, 9999999999999, ?, N'spa-dom')
                """).param(principalIndex).update();

        // Revoke disables account, clears $.portalUserId, deactivates student-only user, and purges Spring Session
        RevokeResult revoked = service.revokeStudentLogin(ds, schoolOneRegistrarId, studentOneId, "spa-dom");
        assertThat(revoked.ok()).isTrue();
        assertThat(revoked.revokedUserId()).isEqualTo(enabled.userId());
        assertThat(revoked.deactivatedUser()).isTrue();
        assertThat(revoked.purgedSessionsCount()).isEqualTo(1);

        Integer remainingSessions = JdbcClient.create(opsDs)
                .sql("SELECT COUNT(*) FROM dbo.spring_session WHERE principal_name = ?")
                .param(principalIndex)
                .query(Integer.class)
                .single();
        assertThat(remainingSessions).isZero();

        PortalHomeView afterRevoke = portalAccessService.resolvePortalHome(ds, enabled.userId());
        assertThat(afterRevoke.primaryRole()).isEqualTo(ViewerRole.NONE);
        assertThat(afterRevoke.ownStudentId()).isNull();

        String userStatus = JdbcClient.create(ds)
                .sql("SELECT status FROM dbo.users WHERE id = ?")
                .param(enabled.userId())
                .query(String.class)
                .single();
        assertThat(userStatus).isEqualTo("inactive");

        // Audit rows carry actor_user_id = schoolOneRegistrarId
        Integer auditRows = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'student_portal_accounts' AND actor_user_id = ?")
                .param(schoolOneRegistrarId)
                .query(Integer.class)
                .single();
        assertThat(auditRows).isGreaterThanOrEqualTo(2);
    }

    @Test
    void antiCrossWiringRefusesStaffProfileBreakGlassGuardianOtherStudentAndInactiveStudent() {
        // Active staff role
        ProvisionResult staffRoleRefused = service.enableStudentLogin(
                ds, districtAdminId, studentTwoId, "protected-staff@spa-dom.test", false);
        assertThat(staffRoleRefused.ok()).isFalse();
        assertThat(staffRoleRefused.problem()).isNotNull();
        assertThat(staffRoleRefused.error()).containsIgnoringCase("staff");

        // Staff profile
        ProvisionResult staffProfileRefused = service.enableStudentLogin(
                ds, districtAdminId, studentTwoId, "staff-profile@spa-dom.test", false);
        assertThat(staffProfileRefused.ok()).isFalse();
        assertThat(staffProfileRefused.problem()).isNotNull();
        assertThat(staffProfileRefused.error()).containsIgnoringCase("staff");

        // Local break-glass account
        ProvisionResult localRefused = service.enableStudentLogin(
                ds, districtAdminId, studentTwoId, "breakglass@spa-dom.test", false);
        assertThat(localRefused.ok()).isFalse();
        assertThat(localRefused.problem()).isNotNull();

        // Linked guardian account
        ProvisionResult linkedGuardianRefused = service.enableStudentLogin(
                ds, districtAdminId, studentTwoId, "guardian-user@family.test", false);
        assertThat(linkedGuardianRefused.ok()).isFalse();
        assertThat(linkedGuardianRefused.error()).containsIgnoringCase("guardian");

        // Unlinked active guardian email
        ProvisionResult unlinkedGuardianRefused = service.enableStudentLogin(
                ds, districtAdminId, studentTwoId, "unlinked-guardian@family.test", false);
        assertThat(unlinkedGuardianRefused.ok()).isFalse();
        assertThat(unlinkedGuardianRefused.error()).containsIgnoringCase("guardian");

        // Inactive student
        ProvisionResult inactiveRefused = service.enableStudentLogin(
                ds, districtAdminId, studentInactiveId, "withdrawn@students.spa-dom.test", false);
        assertThat(inactiveRefused.ok()).isFalse();
        assertThat(inactiveRefused.error()).containsIgnoringCase("active");

        // Already assigned to another student
        ProvisionResult ownerEnabled = service.enableStudentLogin(
                ds, districtAdminId, studentSchoolTwoId, "unique-student@students.spa-dom.test", false);
        assertThat(ownerEnabled.ok()).isTrue();

        ProvisionResult otherStudentRefused = service.enableStudentLogin(
                ds, districtAdminId, studentTwoId, "unique-student@students.spa-dom.test", false);
        assertThat(otherStudentRefused.ok()).isFalse();
        assertThat(otherStudentRefused.error()).containsIgnoringCase("another student");
    }

    @Test
    void oidcDomainDetectionSurfacesOidcSsoMode() {
        ProvisionResult oidcResult = service.enableStudentLogin(
                ds, districtAdminId, studentOidcId, "nadia.kowalski@students-sso.spa-dom.test", false);

        assertThat(oidcResult.ok()).isTrue();
        assertThat(oidcResult.authMode()).isEqualTo(StudentPortalAccountModels.AUTH_MODE_OIDC_SSO);

        StudentPortalStatus status = service.loadStudentStatus(ds, districtAdminId, studentOidcId).orElseThrow();
        assertThat(status.authMode()).isEqualTo(StudentPortalAccountModels.AUTH_MODE_OIDC_SSO);
    }

    @Test
    void schoolScopeAndRolePermissionsAreEnforcedStrictly() {
        // Teacher without portals.student_accounts_manage is denied
        assertThatThrownBy(() -> service.enableStudentLogin(
                ds, teacherNoPermId, studentTwoId, "blocked@students.spa-dom.test", false))
                .isInstanceOf(StudentPortalAccessDeniedException.class);

        // School 1 registrar cannot manage School 2 student
        assertThatThrownBy(() -> service.enableStudentLogin(
                ds, schoolOneRegistrarId, studentSchoolTwoId, "wrong-school@students.spa-dom.test", false))
                .isInstanceOf(StudentPortalAccessDeniedException.class);
    }

    @Test
    void bulkPreviewAndCommitSkipsAlreadyEnabledAndConflictsWhileProvisioningReadyRows() {
        JdbcClient jdbc = JdbcClient.create(ds);
        long bulkReadyId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'BULK-901', N'Elena', N'Vargas', N'09', 2030, N'active')
                """.formatted(schoolOneId));
        long bulkAlreadyId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'BULK-902', N'Mateo', N'Silva', N'09', 2030, N'active')
                """.formatted(schoolOneId));
        long bulkConflictId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'BULK-903', N'Sam', N'Conflict', N'09', 2030, N'active')
                """.formatted(schoolOneId));

        assertThat(service.enableStudentLogin(
                ds, districtAdminId, bulkAlreadyId, "bulk-902@students.spa-dom.test", false).ok()).isTrue();

        Map<Long, String> overrides = Map.of(bulkConflictId, "protected-staff@spa-dom.test");
        BulkStudentPortalPreview preview = service.previewBulkProvision(
                ds, districtAdminId, schoolOneId, "09", "{sis_id}@students.spa-dom.test", overrides);

        assertThat(preview.totalMatched()).isEqualTo(3);
        assertThat(preview.readyCount()).isEqualTo(1);
        assertThat(preview.alreadyEnabledCount()).isEqualTo(1);
        assertThat(preview.conflictCount()).isEqualTo(1);
        assertThat(preview.rows())
                .filteredOn(r -> r.studentId() == bulkReadyId)
                .singleElement()
                .satisfies(r -> {
                    assertThat(r.status()).isEqualTo(StudentPortalAccountModels.BULK_STATUS_READY);
                    assertThat(r.proposedEmail()).isEqualTo("bulk-901@students.spa-dom.test");
                });
        assertThat(preview.rows())
                .filteredOn(r -> r.studentId() == bulkConflictId)
                .singleElement()
                .satisfies(r -> assertThat(r.status()).isEqualTo(StudentPortalAccountModels.BULK_STATUS_CONFLICT_STAFF));

        BulkStudentPortalCommitResult commit = service.bulkProvisionStudents(
                ds, districtAdminId, schoolOneId, "09", "{sis_id}@students.spa-dom.test", overrides, false);

        assertThat(commit.provisionedCount()).isEqualTo(1);
        assertThat(commit.skippedAlreadyEnabledCount()).isEqualTo(1);
        assertThat(commit.skippedConflictCount()).isEqualTo(1);

        StudentPortalStatus newlyProvisioned = service.loadStudentStatus(ds, districtAdminId, bulkReadyId).orElseThrow();
        assertThat(newlyProvisioned.enabled()).isTrue();
        assertThat(newlyProvisioned.email()).isEqualTo("bulk-901@students.spa-dom.test");
        assertThat(portalAccessService.resolvePortalHome(ds, newlyProvisioned.userId()).primaryRole())
                .isEqualTo(ViewerRole.STUDENT);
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
