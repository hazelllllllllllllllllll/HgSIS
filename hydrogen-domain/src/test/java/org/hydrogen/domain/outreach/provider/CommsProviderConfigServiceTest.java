package org.hydrogen.domain.outreach.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsAccessDeniedException;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SaveSmtpConfigCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SaveTwilioConfigCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SmtpConfigView;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SmtpRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioConfigView;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioRuntimeConfig;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * Real SQL Server tests for {@link CommsProviderConfigService} and {@link CommsProviderDomainConfig}:
 * independent KEK fail-closed policy, AES-256-GCM envelope encryption, write-only secret preservation,
 * SHA-256-only {@code dbo.record_changes} auditing, cross-district &amp; cross-provider AAD binding,
 * and RBAC enforcement.
 */
class CommsProviderConfigServiceTest {

    private static final String TEST_KEK = Base64.getEncoder().encodeToString(
            "comms-test-kek-32-bytes-01234567".getBytes(StandardCharsets.US_ASCII));
    private static final String DISTRICT_SLUG = "comms-cfg-test";

    private static String db;
    private static DriverManagerDataSource ds;
    private static long districtAdminId;
    private static long itTechId;
    private static long schoolAdminId;
    private static long teacherId;

    private static CommsAccessService accessService;
    private static CommsProviderConfigService configService;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("comms_cfg_domain");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(district(), ds);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + DISTRICT_SLUG + "', N'Pinecrest Schools')");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Pinecrest High')");

        districtAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@pine.test', N'Dana Admin')");
        itTechId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'tech@pine.test', N'Theo Tech')");
        schoolAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'principal@pine.test', N'Pat Principal')");
        teacherId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@pine.test', N'Taylor Teacher')");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(itTechId, "it_technician", null);
        assignRole(schoolAdminId, "school_admin", schoolId);
        assignRole(teacherId, "teacher", schoolId);

        accessService = new CommsAccessService();
        byte[] kekBytes = Base64.getDecoder().decode(TEST_KEK);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey("kek-v1", kekBytes)));
        configService = new CommsProviderConfigService(accessService, cipher, new AppLockService(), new MockEnvironment());
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void dedicatedCipherFailsClosedInProductionAndNeverFallsBackToAuthSecret() {
        CommsProviderDomainConfig cfg = new CommsProviderDomainConfig();
        ObjectProvider<KeyRing> emptyRing = emptyProvider();

        // Production with auth secret set but comms KEK missing -> MUST fail closed.
        MockEnvironment prodEnv = new MockEnvironment()
                .withProperty("hydrogen.auth.secret-key", TEST_KEK);
        assertThatThrownBy(() -> cfg.commsProviderCipher(prodEnv, emptyRing))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(CommsProviderDomainConfig.PROP_KEK)
                .hasMessageContaining("hydrogen.auth.secret-key");

        // Conformance profile -> uses deterministic conformance-only KEK.
        MockEnvironment confEnv = new MockEnvironment();
        confEnv.setActiveProfiles(CommsProviderDomainConfig.CONFORMANCE_PROFILE);
        DistrictEnvelopeCipher confCipher = cfg.commsProviderCipher(confEnv, emptyRing);
        assertThat(confCipher).isNotNull();

        // Explicit KEK -> succeeds.
        MockEnvironment configuredEnv = new MockEnvironment()
                .withProperty(CommsProviderDomainConfig.PROP_KEK, TEST_KEK);
        DistrictEnvelopeCipher prodCipher = cfg.commsProviderCipher(configuredEnv, emptyRing);
        assertThat(prodCipher).isNotNull();
    }

    @Test
    void smtpAndTwilioSecretsAreEncryptedAtRestPreservedOnBlankUpdateAndHashedOnlyInRecordChanges() throws SQLException {
        String rawSmtpPass = "Smtp-UltraSecret-Pass-9988!";
        String rawTwilioToken = "twilio-super-secret-auth-token-776655";
        String twilioSid = "AC1234567890abcdef1234567890abcdef";

        ServiceResult<SmtpConfigView> smtpSaved = configService.saveSmtpConfig(
                ds, DISTRICT_SLUG, districtAdminId,
                new SaveSmtpConfigCommand(
                        true, "smtp.pinecrest.test", 587, "starttls",
                        "smtp-mailer", "noreply@pinecrest.test", "Pinecrest Schools", rawSmtpPass));
        assertThat(smtpSaved.ok()).isTrue();
        assertThat(smtpSaved.value().enabled()).isTrue();
        assertThat(smtpSaved.value().hasPassword()).isTrue();
        assertThat(smtpSaved.value().toString()).doesNotContain(rawSmtpPass);

        ServiceResult<TwilioConfigView> twilioSaved = configService.saveTwilioConfig(
                ds, DISTRICT_SLUG, districtAdminId,
                new SaveTwilioConfigCommand(
                        true, twilioSid, "+17345550100", "https://pinecrest.test", rawTwilioToken));
        assertThat(twilioSaved.ok()).isTrue();
        assertThat(twilioSaved.value().enabled()).isTrue();
        assertThat(twilioSaved.value().hasAuthToken()).isTrue();
        assertThat(twilioSaved.value().toString()).doesNotContain(rawTwilioToken);

        // Raw database ciphertext must NEVER contain plaintext secrets.
        String smtpCiphertext = queryScalar("SELECT secret_ciphertext FROM dbo.comms_provider_configs WHERE provider_type = N'smtp'");
        String twilioCiphertext = queryScalar("SELECT secret_ciphertext FROM dbo.comms_provider_configs WHERE provider_type = N'twilio'");
        assertThat(smtpCiphertext).isNotBlank().doesNotContain(rawSmtpPass);
        assertThat(twilioCiphertext).isNotBlank().doesNotContain(rawTwilioToken);

        // Runtime resolution decrypts cleanly and redacts toString().
        SmtpRuntimeConfig smtpRuntime = configService.resolveEffectiveSmtpConfig(ds, DISTRICT_SLUG).orElseThrow();
        assertThat(smtpRuntime.password()).isEqualTo(rawSmtpPass);
        assertThat(smtpRuntime.toString()).doesNotContain(rawSmtpPass);

        TwilioRuntimeConfig twilioRuntime = configService.resolveEffectiveTwilioConfig(ds, DISTRICT_SLUG).orElseThrow();
        assertThat(twilioRuntime.authToken()).isEqualTo(rawTwilioToken);
        assertThat(twilioRuntime.toString()).doesNotContain(rawTwilioToken);

        // Blank secret update preserves existing encrypted secret!
        ServiceResult<SmtpConfigView> updatedNoPass = configService.saveSmtpConfig(
                ds, DISTRICT_SLUG, districtAdminId,
                new SaveSmtpConfigCommand(
                        true, "smtp.pinecrest.test", 465, "smtps",
                        "smtp-mailer", "alerts@pinecrest.test", "Pinecrest Alerts", ""));
        assertThat(updatedNoPass.ok()).isTrue();
        assertThat(updatedNoPass.value().hasPassword()).isTrue();
        assertThat(configService.resolveEffectiveSmtpConfig(ds, DISTRICT_SLUG).orElseThrow().password())
                .isEqualTo(rawSmtpPass);

        // Cross-district and cross-provider AAD transplant MUST throw EnvelopeCryptoException!
        assertThatThrownBy(() -> configService.decryptSecret(smtpCiphertext, "other-district", "smtp", "kek-v1"))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> configService.decryptSecret(smtpCiphertext, DISTRICT_SLUG, "twilio", "kek-v1"))
                .isInstanceOf(EnvelopeCryptoException.class);

        // dbo.record_changes must NEVER contain raw secrets or raw ciphertext — ONLY 64-char SHA-256 hex!
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT column_name, old_value, new_value
                        FROM dbo.record_changes
                        WHERE table_name = N'comms_provider_configs'
                        """)) {
            int hashCount = 0;
            while (rs.next()) {
                String col = rs.getString("column_name");
                String oldVal = rs.getString("old_value");
                String newVal = rs.getString("new_value");
                assertThat(col).isNotEqualTo("secret_ciphertext");
                for (String val : List.of(oldVal == null ? "" : oldVal, newVal == null ? "" : newVal)) {
                    assertThat(val).doesNotContain(rawSmtpPass);
                    assertThat(val).doesNotContain(rawTwilioToken);
                    assertThat(val).doesNotContain(smtpCiphertext);
                    assertThat(val).doesNotContain(twilioCiphertext);
                }
                if ("secret_ciphertext_sha256".equals(col) && newVal != null) {
                    assertThat(newVal).matches("^[0-9A-F]{64}$");
                    hashCount++;
                }
            }
            assertThat(hashCount).isGreaterThanOrEqualTo(2);
        }
    }

    @Test
    void rbacEnforcesManageVsViewPermissionsAndRejectsInvalidInputs() {
        // IT technician and school admin can view config posture, NOT modify it.
        assertThat(configService.getSmtpConfigView(ds, itTechId)).isNotNull();
        assertThat(configService.getSmtpConfigView(ds, schoolAdminId)).isNotNull();

        assertThatThrownBy(() -> configService.saveSmtpConfig(
                ds, DISTRICT_SLUG, itTechId,
                new SaveSmtpConfigCommand(false, "smtp.test", 587, "starttls", "", "a@b.test", "", "")))
                .isInstanceOf(CommsAccessDeniedException.class);

        // Teacher cannot even view comms health/config.
        assertThatThrownBy(() -> configService.getSmtpConfigView(ds, teacherId))
                .isInstanceOf(CommsAccessDeniedException.class);

        // Reject plaintext TLS mode & invalid port.
        ServiceResult<SmtpConfigView> badSmtp = configService.saveSmtpConfig(
                ds, DISTRICT_SLUG, districtAdminId,
                new SaveSmtpConfigCommand(true, "smtp.test", 70000, "none", "", "not-an-email", "", ""));
        assertThat(badSmtp.ok()).isFalse();
        assertThat(badSmtp.problems()).hasSizeGreaterThanOrEqualTo(3);

        // Reject invalid Twilio SID & non-https webhook URL.
        ServiceResult<TwilioConfigView> badTwilio = configService.saveTwilioConfig(
                ds, DISTRICT_SLUG, districtAdminId,
                new SaveTwilioConfigCommand(true, "BADSID", "123", "http://evil.example.com", ""));
        assertThat(badTwilio.ok()).isFalse();
        assertThat(badTwilio.problems()).hasSizeGreaterThanOrEqualTo(3);
    }

    private static ObjectProvider<KeyRing> emptyProvider() {
        return new ObjectProvider<>() {
            @Override
            public KeyRing getObject() {
                throw new UnsupportedOperationException();
            }

            @Override
            public KeyRing getIfAvailable() {
                return null;
            }

            @Override
            public KeyRing getIfUnique() {
                return null;
            }
        };
    }

    private static String queryScalar(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolId);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                DISTRICT_SLUG, "Pinecrest Schools", Set.of("pinecrest.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
