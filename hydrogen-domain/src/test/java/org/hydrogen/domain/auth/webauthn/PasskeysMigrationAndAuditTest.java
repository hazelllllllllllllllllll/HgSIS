package org.hydrogen.domain.auth.webauthn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.TotpService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server 2022 migration, trigger, {@code sis_query} DENY, atomic challenge replay, sign-count clone
 * detection, and hardware-only policy tests for {@code V036__passkeys_webauthn.sql} and {@link PasskeyService}.
 */
class PasskeysMigrationAndAuditTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int AUTH_EVENTS_IMMUTABLE = 51021;
    private static final String RP_ID = "lincoln.sis.example.org";
    private static final String ORIGIN = "https://lincoln.sis.example.org";

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static PasskeyService passkeys;

    private static long adminUserId;
    private static long staffUserId;
    private static long portalUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("v036_passkeys");
        TenantDescriptor tenant = new TenantDescriptor(
                "lincoln", "Lincoln Public Schools", Set.of(RP_ID),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        AuthSecrets secrets = new AuthSecrets("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        AuthIdentityRepository identities = new AuthIdentityRepository();
        Clock clock = Clock.systemUTC();
        TotpService totp = new TotpService(secrets, clock);
        passkeys = new PasskeyService(secrets, identities, totp, new WebAuthnVerifier(), clock);

        jdbc.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'lincoln', N'Lincoln Public Schools')").update();
        jdbc.sql("INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Lincoln High')").update();

        adminUserId = insertUser("admin@lincoln.test", "Ada Admin");
        staffUserId = insertUser("nurse@lincoln.test", "Nora Nurse");
        portalUserId = insertUser("parent@lincoln.test", "Pat Guardian");

        assignRole(adminUserId, "district_admin");
        assignRole(staffUserId, "school_nurse");
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void v036SchemaInvariantsPermissionSeedNoCascadeAndSisQueryDeny() throws SQLException {
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.permissions WHERE permission_key = N'security.passkeys_manage' AND sort_order = 1770")
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = N'district_admin' AND rp.permission_key = N'security.passkeys_manage'
                        """).query(Integer.class).single()).isEqualTo(1);

        // Zero CASCADE foreign keys on V036 tables; zero CREATE SECURITY POLICY.
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM sys.foreign_keys
                        WHERE delete_referential_action <> 0
                          AND OBJECT_NAME(parent_object_id) IN (
                              'user_passkeys', 'webauthn_challenges', 'district_passkey_policies', 'auth_events'
                          )
                        """).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM sys.security_policies").query(Integer.class).single()).isZero();

        // Explicit DENY SELECT, INSERT, UPDATE, DELETE on all 4 new tables to sis_query.
        try (Connection conn = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
                Statement st = conn.createStatement()) {
            st.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
            for (String table : List.of("dbo.user_passkeys", "dbo.webauthn_challenges",
                    "dbo.district_passkey_policies", "dbo.auth_events")) {
                assertThat(sqlErrorCode(st, "SELECT TOP 1 * FROM " + table)).as("SELECT " + table).isEqualTo(PERMISSION_DENIED);
                assertThat(sqlErrorCode(st, "DELETE FROM " + table)).as("DELETE " + table).isEqualTo(PERMISSION_DENIED);
            }
        }
    }

    @Test
    void recordChangesAuditsMetadataOnlyAndAuthEventsBlocksUpdateAndDeleteWith51021() throws Exception {
        WebAuthnTestAuthenticator auth = WebAuthnTestAuthenticator.createEs256();
        PasskeyService.RegistrationOptions opts = passkeys.beginRegistration(
                ds, "lincoln", "Lincoln Public Schools", staffUserId, RP_ID, ORIGIN, "10.0.0.1");
        int flags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV;
        var reg = auth.buildRegistration(opts.challenge(), RP_ID, ORIGIN, flags, 1L);

        PasskeyService.PasskeyRow created = passkeys.completeRegistration(
                ds, "lincoln", staffUserId, "Clinic YubiKey", reg.clientDataJson(), reg.attestationObject(),
                reg.credentialId(), List.of("usb"), RP_ID, ORIGIN, "10.0.0.1");

        passkeys.renameOwnPasskey(ds, staffUserId, created.id(), "Clinic YubiKey 5C", created.rowVersion(), "10.0.0.1");
        passkeys.adminRevokePasskey(ds, adminUserId, created.id(), "Lost key", "10.0.0.2");

        // Verify metadata & actor audited in dbo.record_changes, NEVER raw key bytes or credential_id.
        List<String> auditedColumns = jdbc.sql("""
                        SELECT DISTINCT column_name FROM dbo.record_changes
                         WHERE table_name = N'user_passkeys' AND record_id = ?
                        """).param(created.id()).query(String.class).list();
        assertThat(auditedColumns).contains("label", "revoked_at", "revoked_by_user_id", "revocation_reason");
        assertThat(auditedColumns).doesNotContain("public_key_cose", "credential_id", "credential_id_b64url", "credential_id_hash");

        Long revokeActor = jdbc.sql("""
                        SELECT TOP 1 actor_user_id FROM dbo.record_changes
                         WHERE table_name = N'user_passkeys' AND record_id = ? AND column_name = N'revoked_by_user_id'
                        """).param(created.id()).query(Long.class).single();
        assertThat(revokeActor).isEqualTo(adminUserId);

        // dbo.auth_events immutability trigger MUST throw 51021 on UPDATE and DELETE.
        long eventId = jdbc.sql("SELECT TOP 1 id FROM dbo.auth_events WHERE passkey_id = ? ORDER BY id DESC")
                .param(created.id()).query(Long.class).single();
        try (Connection conn = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
                Statement st = conn.createStatement()) {
            assertThat(sqlErrorCode(st, "UPDATE dbo.auth_events SET outcome = N'failed' WHERE id = " + eventId))
                    .isEqualTo(AUTH_EVENTS_IMMUTABLE);
            assertThat(sqlErrorCode(st, "DELETE FROM dbo.auth_events WHERE id = " + eventId))
                    .isEqualTo(AUTH_EVENTS_IMMUTABLE);
        }
    }

    @Test
    void atomicChallengePreventsSequentialAndConcurrentTwoThreadReplay() throws Exception {
        WebAuthnTestAuthenticator auth = WebAuthnTestAuthenticator.createEs256();
        int flags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV | AuthenticatorData.FLAG_BE | AuthenticatorData.FLAG_BS;
        PasskeyService.PasskeyRow created = register(portalUserId, auth, "Family Phone", flags, 0L);

        // Sequential replay fails closed.
        PasskeyService.AssertionOptions opt1 = passkeys.beginAuthentication(ds, "lincoln", RP_ID, ORIGIN, "10.0.0.10");
        var assertion1 = auth.buildAssertion(opt1.challenge(), RP_ID, ORIGIN, flags, 0L);
        PasskeyService.AuthenticationResult first = passkeys.completeAuthentication(
                ds, "lincoln", created.credentialIdB64Url() == null ? auth.credentialId : auth.credentialId,
                assertion1.clientDataJson(), assertion1.authenticatorData(), assertion1.signature(),
                passkeys.userHandleBytes("lincoln", portalUserId), RP_ID, ORIGIN, "10.0.0.10");
        assertThat(first.user().id()).isEqualTo(portalUserId);

        assertThatThrownBy(() -> passkeys.completeAuthentication(
                ds, "lincoln", auth.credentialId, assertion1.clientDataJson(), assertion1.authenticatorData(),
                assertion1.signature(), passkeys.userHandleBytes("lincoln", portalUserId), RP_ID, ORIGIN, "10.0.0.10"))
                .isInstanceOf(WebAuthnException.class)
                .extracting(e -> ((WebAuthnException) e).reason())
                .isEqualTo(WebAuthnException.Reason.INVALID_CHALLENGE);

        // Concurrent two-thread replay race: strictly 1 succeeds, 1 fails.
        PasskeyService.AssertionOptions opt2 = passkeys.beginAuthentication(ds, "lincoln", RP_ID, ORIGIN, "10.0.0.11");
        var assertion2 = auth.buildAssertion(opt2.challenge(), RP_ID, ORIGIN, flags, 0L);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        passkeys.completeAuthentication(
                                ds, "lincoln", auth.credentialId, assertion2.clientDataJson(),
                                assertion2.authenticatorData(), assertion2.signature(),
                                passkeys.userHandleBytes("lincoln", portalUserId), RP_ID, ORIGIN, "10.0.0.11");
                        successes.incrementAndGet();
                    } catch (WebAuthnException e) {
                        failures.incrementAndGet();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(successes.get()).isEqualTo(1);
        assertThat(failures.get()).isEqualTo(1);
    }

    @Test
    void signCountRollbackAutoRevokesAndLogsCloneWhileSyncedZeroCounterSucceeds() throws Exception {
        // 1. Hardware key with monotonic signCount: 1 -> 5 succeeds, 5 -> 4 triggers clone auto-revocation.
        WebAuthnTestAuthenticator hwKey = WebAuthnTestAuthenticator.createEs256();
        int hwFlags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV;
        PasskeyService.PasskeyRow hwRow = register(staffUserId, hwKey, "Hardware Counter Key", hwFlags, 1L);

        PasskeyService.AssertionOptions opt5 = passkeys.beginAuthentication(ds, "lincoln", RP_ID, ORIGIN, "10.0.0.20");
        var a5 = hwKey.buildAssertion(opt5.challenge(), RP_ID, ORIGIN, hwFlags, 5L);
        passkeys.completeAuthentication(ds, "lincoln", hwKey.credentialId, a5.clientDataJson(),
                a5.authenticatorData(), a5.signature(), null, RP_ID, ORIGIN, "10.0.0.20");

        assertThat(jdbc.sql("SELECT sign_count FROM dbo.user_passkeys WHERE id = ?")
                .param(hwRow.id()).query(Long.class).single()).isEqualTo(5L);

        PasskeyService.AssertionOptions opt4 = passkeys.beginAuthentication(ds, "lincoln", RP_ID, ORIGIN, "10.0.0.20");
        var a4 = hwKey.buildAssertion(opt4.challenge(), RP_ID, ORIGIN, hwFlags, 4L);
        assertThatThrownBy(() -> passkeys.completeAuthentication(ds, "lincoln", hwKey.credentialId, a4.clientDataJson(),
                a4.authenticatorData(), a4.signature(), null, RP_ID, ORIGIN, "10.0.0.20"))
                .isInstanceOf(WebAuthnException.class)
                .extracting(e -> ((WebAuthnException) e).reason())
                .isEqualTo(WebAuthnException.Reason.CLONE_DETECTED);

        // Must be auto-revoked with clone_suspected_at and passkey_clone_detected logged.
        Integer cloneRevoked = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.user_passkeys
                         WHERE id = ? AND clone_suspected_at IS NOT NULL AND revoked_at IS NOT NULL
                        """).param(hwRow.id()).query(Integer.class).single();
        assertThat(cloneRevoked).isEqualTo(1);
        Integer cloneEvent = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.auth_events
                         WHERE passkey_id = ? AND event_type = N'passkey_clone_detected' AND outcome = N'blocked'
                        """).param(hwRow.id()).query(Integer.class).single();
        assertThat(cloneEvent).isEqualTo(1);

        // 2. Synced passkey staying 0 -> 0 -> 0 must succeed with zero false positives.
        WebAuthnTestAuthenticator synced = WebAuthnTestAuthenticator.createEd25519();
        int syncedFlags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV
                | AuthenticatorData.FLAG_BE | AuthenticatorData.FLAG_BS;
        register(portalUserId, synced, "Synced Passkey", syncedFlags, 0L);

        for (int i = 0; i < 3; i++) {
            PasskeyService.AssertionOptions opt = passkeys.beginAuthentication(ds, "lincoln", RP_ID, ORIGIN, "10.0.0.21");
            var assertion = synced.buildAssertion(opt.challenge(), RP_ID, ORIGIN, syncedFlags, 0L);
            PasskeyService.AuthenticationResult res = passkeys.completeAuthentication(
                    ds, "lincoln", synced.credentialId, assertion.clientDataJson(), assertion.authenticatorData(),
                    assertion.signature(), null, RP_ID, ORIGIN, "10.0.0.21");
            assertThat(res.secondFactorVerified()).isTrue();
        }
    }

    @Test
    void hardwareOnlyPolicyForDistrictAdminRejectsSyncedKeysAndAcceptsHardwareKeys() throws Exception {
        PasskeyService.DistrictPasskeyPolicy current = passkeys.loadPolicy(ds);
        passkeys.updatePolicy(ds, adminUserId, new PasskeyService.PolicyUpdate(
                true, true, false, true, true, 10, current.rowVersion()), "10.0.0.30");
        try {
            // Synced key (BE = 1) must be rejected for district_admin.
            WebAuthnTestAuthenticator synced = WebAuthnTestAuthenticator.createEs256();
            PasskeyService.RegistrationOptions opts = passkeys.beginRegistration(
                    ds, "lincoln", "Lincoln Public Schools", adminUserId, RP_ID, ORIGIN, "10.0.0.30");
            assertThat(opts.authenticatorAttachment()).isEqualTo("cross-platform");
            assertThat(opts.userVerification()).isEqualTo("required");

            int syncedFlags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV
                    | AuthenticatorData.FLAG_BE | AuthenticatorData.FLAG_BS;
            var regSynced = synced.buildRegistration(opts.challenge(), RP_ID, ORIGIN, syncedFlags, 0L);
            assertThatThrownBy(() -> passkeys.completeRegistration(
                    ds, "lincoln", adminUserId, "Synced Cloud Key", regSynced.clientDataJson(),
                    regSynced.attestationObject(), regSynced.credentialId(), List.of("internal"),
                    RP_ID, ORIGIN, "10.0.0.30"))
                    .isInstanceOf(WebAuthnException.class)
                    .extracting(e -> ((WebAuthnException) e).reason())
                    .isEqualTo(WebAuthnException.Reason.POLICY_VIOLATION);

            // Hardware-bound key (BE = 0) with UV = 1 succeeds.
            WebAuthnTestAuthenticator hw = WebAuthnTestAuthenticator.createEs256();
            PasskeyService.RegistrationOptions opts2 = passkeys.beginRegistration(
                    ds, "lincoln", "Lincoln Public Schools", adminUserId, RP_ID, ORIGIN, "10.0.0.30");
            int hwFlags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV;
            var regHw = hw.buildRegistration(opts2.challenge(), RP_ID, ORIGIN, hwFlags, 1L);
            PasskeyService.PasskeyRow created = passkeys.completeRegistration(
                    ds, "lincoln", adminUserId, "Admin YubiKey 5C", regHw.clientDataJson(),
                    regHw.attestationObject(), regHw.credentialId(), List.of("usb"),
                    RP_ID, ORIGIN, "10.0.0.30");
            assertThat(created.backupEligible()).isFalse();
            assertThat(created.userVerifiedCapable()).isTrue();
        } finally {
            PasskeyService.DistrictPasskeyPolicy updated = passkeys.loadPolicy(ds);
            passkeys.updatePolicy(ds, adminUserId, new PasskeyService.PolicyUpdate(
                    true, true, false, false, true, 10, updated.rowVersion()), "10.0.0.30");
        }
    }

    private static PasskeyService.PasskeyRow register(
            long userId, WebAuthnTestAuthenticator auth, String label, int flags, long signCount) throws Exception {
        PasskeyService.RegistrationOptions opts = passkeys.beginRegistration(
                ds, "lincoln", "Lincoln Public Schools", userId, RP_ID, ORIGIN, "10.0.0.1");
        var reg = auth.buildRegistration(opts.challenge(), RP_ID, ORIGIN, flags, signCount);
        return passkeys.completeRegistration(
                ds, "lincoln", userId, label, reg.clientDataJson(), reg.attestationObject(),
                reg.credentialId(), List.of("usb"), RP_ID, ORIGIN, "10.0.0.1");
    }

    private static long insertUser(String email, String name) {
        jdbc.sql("INSERT INTO dbo.users (email, display_name) VALUES (?, ?)").params(email, name).update();
        return jdbc.sql("SELECT id FROM dbo.users WHERE email = ?").param(email).query(Long.class).single();
    }

    private static void assignRole(long userId, String roleKey) {
        jdbc.sql("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                        SELECT ?, id, NULL FROM dbo.roles WHERE role_key = ?
                        """).params(userId, roleKey).update();
    }

    private static int sqlErrorCode(Statement st, String sql) {
        try {
            st.execute(sql);
        } catch (SQLException e) {
            return e.getErrorCode();
        }
        throw new AssertionError("Expected SQL Server to refuse: " + sql);
    }
}
