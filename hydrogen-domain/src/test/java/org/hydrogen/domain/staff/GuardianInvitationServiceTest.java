package org.hydrogen.domain.staff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.staff.StaffModels.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link GuardianInvitationService}:
 * bulk issuance, print-letter payload without persisting raw tokens, resend/revoke,
 * anti-enumeration redemption, DOB &amp; last-name verification, staff/guardian/student anti-takeover,
 * and atomic double-redemption prevention.
 */
class GuardianInvitationServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant FIXED_NOW = Instant.parse("2026-09-10T15:00:00Z");

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static List<OutreachSendRequest> sentEmails;
    private static GuardianInvitationService service;
    private static PortalAccessService portalAccessService;

    private static long schoolOneId;
    private static long districtAdminId;
    private static long staffUserId;
    private static long teacherNoPermId;
    private static long studentWithDobId;
    private static long studentNoDobId;
    private static long studentCustodyId;
    private static long guardianOneId;
    private static long guardianNoDobId;
    private static long guardianCustodyId;
    private static long guardianTakeoverTargetId;
    private static long studentTakeoverId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("guardian_inv_domain");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        TenantDescriptor tenant = new TenantDescriptor(
                "inv-dom",
                "Traverse Bay Schools",
                Set.of("inv-dom.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'inv-dom', N'Traverse Bay Schools')");
        schoolOneId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Bayview High', N'03301')");

        districtAdminId = createUserWithRole(jdbc, "admin@inv-dom.test", "Devon Admin", "district_admin", null);
        staffUserId = createUserWithRole(jdbc, "staff-target@inv-dom.test", "Protected Staff", "school_admin", schoolOneId);
        teacherNoPermId = createUserWithRole(jdbc, "teacher@inv-dom.test", "Riley Teacher", "teacher", schoolOneId);

        studentWithDobId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'INV-1001', N'Amara', N'Patel', N'10', '2011-05-20', N'active')
                """.formatted(schoolOneId));
        studentNoDobId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'INV-1002', N'Lucas', N'Brenner', N'09', NULL, N'active')
                """.formatted(schoolOneId));
        studentCustodyId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'INV-1003', N'Nadia', N'Kowalski', N'11', '2010-08-08', N'active')
                """.formatted(schoolOneId));
        studentTakeoverId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'INV-1004', N'Owen', N'Brooks', N'12', '2009-02-14', N'active')
                """.formatted(schoolOneId));

        guardianOneId = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Priya', N'Patel', N'priya.patel@family.test')");
        guardianNoDobId = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Hannah', N'Brenner', NULL)");
        guardianCustodyId = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Restricted', N'Parent', N'restricted@family.test')");
        guardianTakeoverTargetId = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Jordan', N'Brooks', N'jordan.brooks@family.test')");

        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                + "VALUES (?, ?, N'Mother', 1, N'[]')").params(studentWithDobId, guardianOneId).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                + "VALUES (?, ?, N'Mother', 1, N'[]')").params(studentNoDobId, guardianNoDobId).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                + "VALUES (?, ?, N'Father', 0, N'[\"custody_restricted\"]')").params(studentCustodyId, guardianCustodyId).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                + "VALUES (?, ?, N'Father', 1, N'[]')").params(studentTakeoverId, guardianTakeoverTargetId).update();

        Clock fixedClock = Clock.fixed(FIXED_NOW, DETROIT);
        sentEmails = new ArrayList<>();
        EmailOutreachSender stubEmail = req -> {
            sentEmails.add(req);
            return OutreachSendResult.success("msg-" + sentEmails.size());
        };
        portalAccessService = new PortalAccessService(fixedClock, DETROIT, new WhatIfCalculator());
        service = new GuardianInvitationService(
                new StaffAccessService(),
                portalAccessService,
                new AuthIdentityRepository(),
                stubEmail,
                new AppLockService(),
                fixedClock,
                DETROIT);
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void unlinkedDiscoveryExcludesCustodyRestrictedAndBulkIssuanceNeverPersistsRawTokens() {
        List<UnlinkedGuardianTarget> unlinked = service.listUnlinkedGuardians(ds, districtAdminId, schoolOneId, null);
        assertThat(unlinked).extracting(UnlinkedGuardianTarget::guardianId)
                .contains(guardianOneId, guardianNoDobId, guardianTakeoverTargetId)
                .doesNotContain(guardianCustodyId);

        // Unauthorized teacher blocked
        assertThatThrownBy(() -> service.listUnlinkedGuardians(ds, teacherNoPermId, schoolOneId, null))
                .isInstanceOf(StaffAccessDeniedException.class);

        ServiceResult<BulkInvitationResult> bulk = service.generateBulkInvitations(
                ds, districtAdminId, new BulkInvitationCommand(
                        schoolOneId, "10", null, List.of(), "both", 14,
                        "https://inv-dom.test/portal/activate", "Traverse Bay Schools"));
        assertThat(bulk.ok()).isTrue();
        BulkInvitationResult result = bulk.value();
        assertThat(result.issuedCount()).isEqualTo(1);
        assertThat(result.emailedCount()).isEqualTo(1);
        assertThat(result.printLetters()).hasSize(1);

        PrintInvitationLetter letter = result.printLetters().getFirst();
        String rawCode = letter.rawActivationCode();
        assertThat(rawCode).isNotBlank();
        assertThat(letter.toString()).doesNotContain(rawCode);

        // Verify raw token is NEVER in guardian_invitations or record_changes
        JdbcClient jdbc = JdbcClient.create(ds);
        String storedHash = jdbc.sql("SELECT token_hash FROM dbo.guardian_invitations WHERE id = ?")
                .param(letter.invitationId()).query(String.class).single();
        assertThat(storedHash).isNotEqualTo(rawCode).hasSize(64);

        Integer leakedInAudit = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.record_changes
                        WHERE table_name = N'guardian_invitations'
                          AND (new_value LIKE ? OR old_value LIKE ? OR column_name = N'token_hash')
                        """)
                .params("%" + rawCode + "%", "%" + rawCode + "%")
                .query(Integer.class).single();
        assertThat(leakedInAudit).isZero();

        // Wrong DOB returns identical INVALID_OR_EXPIRED as bad token
        RedeemInvitationResult wrongDob = service.redeemInvitation(ds, new RedeemInvitationCommand(
                rawCode, LocalDate.of(2011, 5, 21), null, "priya.patel@family.test", null));
        RedeemInvitationResult badToken = service.redeemInvitation(ds, new RedeemInvitationCommand(
                "hyd_code_totally_bogus_value", LocalDate.of(2011, 5, 20), null, "priya.patel@family.test", null));
        assertThat(wrongDob.outcome()).isEqualTo(RedeemOutcome.INVALID_OR_EXPIRED);
        assertThat(badToken.outcome()).isEqualTo(RedeemOutcome.INVALID_OR_EXPIRED);

        // Valid redemption binds guardians.user_id atomically and creates email_otp identity
        RedeemInvitationResult claimed = service.redeemInvitation(ds, new RedeemInvitationCommand(
                rawCode, LocalDate.of(2011, 5, 20), null, "priya.patel@family.test", null));
        assertThat(claimed.outcome()).isEqualTo(RedeemOutcome.CLAIMED);
        assertThat(claimed.linkedUserId()).isNotNull();

        Long linkedUser = jdbc.sql("SELECT user_id FROM dbo.guardians WHERE id = ?")
                .param(guardianOneId).query(Long.class).single();
        assertThat(linkedUser).isEqualTo(claimed.linkedUserId());

        Integer otpIdentityCount = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.auth_identities
                        WHERE user_id = ? AND provider = N'email_otp'
                        """).param(linkedUser).query(Integer.class).single();
        assertThat(otpIdentityCount).isEqualTo(1);

        // Double redemption fails closed
        RedeemInvitationResult replay = service.redeemInvitation(ds, new RedeemInvitationCommand(
                rawCode, LocalDate.of(2011, 5, 20), null, "priya.patel@family.test", null));
        assertThat(replay.outcome()).isEqualTo(RedeemOutcome.INVALID_OR_EXPIRED);
    }

    @Test
    void redemptionBlocksStaffAccountTakeoverAndSupportsLastNameFallbackAndRevokeResend() {
        // Issue for studentTakeoverId (DOB 2009-02-14) and attempt to bind to active staffUserId email
        ServiceResult<BulkInvitationResult> issued = service.generateBulkInvitations(
                ds, districtAdminId, new BulkInvitationCommand(
                        schoolOneId, null, "INV-1004", List.of(), "print_letter", 14,
                        "https://inv-dom.test/portal/activate", "Traverse Bay Schools"));
        assertThat(issued.ok()).isTrue();
        String takeoverToken = issued.value().printLetters().getFirst().rawActivationCode();
        long takeoverInvId = issued.value().printLetters().getFirst().invitationId();

        RedeemInvitationResult blockedStaff = service.redeemInvitation(ds, new RedeemInvitationCommand(
                takeoverToken, LocalDate.of(2009, 2, 14), null, "staff-target@inv-dom.test", null));
        assertThat(blockedStaff.outcome()).isEqualTo(RedeemOutcome.ACCOUNT_CONFLICT);

        // Verify staff user was NOT bound to guardianTakeoverTargetId
        Long bound = JdbcClient.create(ds).sql("SELECT user_id FROM dbo.guardians WHERE id = ?")
                .param(guardianTakeoverTargetId).query((rs, n) -> {
                    long v = rs.getLong(1);
                    return rs.wasNull() ? null : v;
                }).optional().orElse(null);
        assertThat(bound).isNull();

        // Resend revokes old invitation and issues a brand-new working token
        ServiceResult<PrintInvitationLetter> resent = service.resendInvitation(
                ds, districtAdminId, takeoverInvId, "https://inv-dom.test/portal/activate", "Traverse Bay Schools");
        assertThat(resent.ok()).isTrue();
        assertThat(resent.value().rawActivationCode()).isNotEqualTo(takeoverToken);

        // Old token is now rejected
        assertThat(service.redeemInvitation(ds, new RedeemInvitationCommand(
                takeoverToken, LocalDate.of(2009, 2, 14), null, "jordan.brooks@family.test", null)).outcome())
                .isEqualTo(RedeemOutcome.INVALID_OR_EXPIRED);

        // Revoke the resent invitation and verify it cannot be claimed
        assertThat(service.revokeInvitation(ds, districtAdminId, resent.value().invitationId()).ok()).isTrue();
        assertThat(service.redeemInvitation(ds, new RedeemInvitationCommand(
                resent.value().rawActivationCode(), LocalDate.of(2009, 2, 14), null, "jordan.brooks@family.test", null)).outcome())
                .isEqualTo(RedeemOutcome.INVALID_OR_EXPIRED);

        // Student without DOB falls back to case-insensitive last name verification
        ServiceResult<BulkInvitationResult> noDobBulk = service.generateBulkInvitations(
                ds, districtAdminId, new BulkInvitationCommand(
                        schoolOneId, null, "INV-1002", List.of(), "print_letter", 14,
                        "https://inv-dom.test/portal/activate", "Traverse Bay Schools"));
        assertThat(noDobBulk.ok()).isTrue();
        String noDobToken = noDobBulk.value().printLetters().getFirst().rawActivationCode();

        assertThat(service.redeemInvitation(ds, new RedeemInvitationCommand(
                noDobToken, null, "WrongLast", "hannah.brenner@family.test", null)).outcome())
                .isEqualTo(RedeemOutcome.INVALID_OR_EXPIRED);

        RedeemInvitationResult noDobClaimed = service.redeemInvitation(ds, new RedeemInvitationCommand(
                noDobToken, null, "brenner", "hannah.brenner@family.test", null));
        assertThat(noDobClaimed.outcome()).isEqualTo(RedeemOutcome.CLAIMED);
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
