package org.hydrogen.domain.auth.saml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.sql.SQLException;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.DirectoryUser;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpRuntimeConfig;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpView;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SaveSamlIdpRequest;
import org.hydrogen.domain.auth.saml.SamlSpKeystoreService.GeneratedSpKeypair;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server and cryptographic verification for {@link SamlSpKeystoreService}, {@link SamlIdpRepository},
 * {@link SamlIdpConfigService}, and SAML extensions on {@link AuthIdentityRepository} ({@code V084}).
 */
class SamlIdpConfigServiceTest {

    private static final String DISTRICT_SLUG = "oakridge";
    private static final String PUBLIC_BASE_URL = "https://oakridge.sis.example.org";

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static AuthSecrets secrets;
    private static SamlSpKeystoreService keystore;
    private static SamlIdpRepository repository;
    private static SamlIdpConfigService service;
    private static AuthIdentityRepository identities;

    private static long adminUserId;
    private static long teacherUserId;
    private static long staffEmailUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("saml_idp_domain_v084");
        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG,
                "Oakridge Public Schools",
                Set.of("oakridge.sis.example.org"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(tenant, ds);
        jdbc = JdbcClient.create(ds);

        secrets = new AuthSecrets("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        keystore = new SamlSpKeystoreService(secrets);
        repository = new SamlIdpRepository();
        service = new SamlIdpConfigService(repository, keystore);
        identities = new AuthIdentityRepository();

        long districtId = jdbc.sql(
                        "INSERT INTO dbo.districts (slug, name) VALUES (N'oakridge', N'Oakridge Public Schools'); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
        jdbc.sql("INSERT INTO dbo.schools (district_id, name) VALUES (?, N'Oakridge High')")
                .param(districtId)
                .update();

        adminUserId = insertUser("admin@oakridge.edu", "Avery Admin");
        teacherUserId = insertUser("teacher@oakridge.edu", "Taylor Teacher");
        staffEmailUserId = insertUser("counselor@oakridge.edu", "Casey Counselor");

        assignRole(adminUserId, "district_admin");
        assignRole(teacherUserId, "teacher");
        assignRole(staffEmailUserId, "counselor");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void canManageSamlGrantsDistrictAdminAndDeniesTeacher() {
        assertThat(service.canManageSaml(ds, adminUserId)).isTrue();
        assertThat(service.canManageSaml(ds, teacherUserId)).isFalse();
        assertThat(service.canManageSaml(ds, 0L)).isFalse();
    }

    @Test
    void saveFromIdpMetadataXmlGeneratesRsa2048KeypairAndResolvesRuntimeOnlyWhenEnabled() throws Exception {
        GeneratedSpKeypair idpSigningPair = keystore.generateSpKeypair("external-idp", "signing", "https://idp.oakridge.edu");
        GeneratedSpKeypair idpEncryptionPair = keystore.generateSpKeypair("external-idp", "encrypt", "https://idp.oakridge.edu");
        String signingCertBody = stripPemFraming(idpSigningPair.spX509CertPem());
        String encryptionCertBody = stripPemFraming(idpEncryptionPair.spX509CertPem());

        String metadataXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <md:EntityDescriptor xmlns:md="urn:oasis:names:tc:SAML:2.0:metadata"
                                     xmlns:ds="http://www.w3.org/2000/09/xmldsig#"
                                     entityID="https://idp.oakridge.edu/saml2/metadata">
                  <md:IDPSSODescriptor protocolSupportEnumeration="urn:oasis:names:tc:SAML:2.0:protocol">
                    <md:KeyDescriptor use="encryption">
                      <ds:KeyInfo><ds:X509Data><ds:X509Certificate>%s</ds:X509Certificate></ds:X509Data></ds:KeyInfo>
                    </md:KeyDescriptor>
                    <md:KeyDescriptor use="signing">
                      <ds:KeyInfo><ds:X509Data><ds:X509Certificate>%s</ds:X509Certificate></ds:X509Data></ds:KeyInfo>
                    </md:KeyDescriptor>
                    <md:NameIDFormat>urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress</md:NameIDFormat>
                    <md:SingleSignOnService Binding="urn:oasis:names:tc:SAML:2.0:bindings:HTTP-POST"
                                            Location="https://idp.oakridge.edu/sso/post"/>
                    <md:SingleSignOnService Binding="urn:oasis:names:tc:SAML:2.0:bindings:HTTP-Redirect"
                                            Location="https://idp.oakridge.edu/sso/redirect"/>
                  </md:IDPSSODescriptor>
                </md:EntityDescriptor>
                """.formatted(encryptionCertBody, signingCertBody);

        SaveSamlIdpRequest req = new SaveSamlIdpRequest(
                null,
                "okta-main",
                "Okta District SAML",
                null,
                null,
                metadataXml,
                null,
                null,
                "email",
                "sis_id",
                true,
                true,
                true,
                "@Oakridge.edu, students.oakridge.edu",
                false);

        SamlIdpView saved = service.saveProvider(ds, DISTRICT_SLUG, adminUserId, req, PUBLIC_BASE_URL);
        assertThat(saved.id()).isPositive();
        assertThat(saved.registrationSlug()).isEqualTo("okta-main");
        assertThat(saved.displayName()).isEqualTo("Okta District SAML");
        assertThat(saved.idpEntityId()).isEqualTo("https://idp.oakridge.edu/saml2/metadata");
        assertThat(saved.idpSsoUrl()).isEqualTo("https://idp.oakridge.edu/sso/redirect");
        assertThat(saved.idpX509CertPem()).isEqualTo(idpSigningPair.spX509CertPem());
        assertThat(saved.spEntityId()).isEqualTo(PUBLIC_BASE_URL + "/saml2/service-provider-metadata/okta-main");
        assertThat(saved.spKeyFingerprintSha256()).matches("^[0-9a-f]{64}$");
        assertThat(saved.allowedEmailDomains()).containsExactly("oakridge.edu", "students.oakridge.edu");
        assertThat(saved.enabled()).isFalse();

        // Disabled provider must not resolve for runtime SSO
        assertThat(service.loadRuntimeByRegistrationId(ds, DISTRICT_SLUG, saved.registrationId(), PUBLIC_BASE_URL))
                .isEmpty();
        assertThat(service.listProviders(ds)).extracting(SamlIdpView::id).contains(saved.id());
        assertThat(service.listEnabledProviders(ds)).extracting(SamlIdpView::id).doesNotContain(saved.id());

        // Enable provider and verify runtime resolution by BOTH saml-{id} and registrationSlug
        service.setEnabled(ds, adminUserId, saved.id(), true);
        assertThat(service.listEnabledProviders(ds)).extracting(SamlIdpView::id).contains(saved.id());

        Optional<SamlIdpRuntimeConfig> byId =
                service.loadRuntimeByRegistrationId(ds, DISTRICT_SLUG, "saml-" + saved.id(), PUBLIC_BASE_URL);
        Optional<SamlIdpRuntimeConfig> bySlug =
                service.loadRuntimeByRegistrationId(ds, DISTRICT_SLUG, "okta-main", PUBLIC_BASE_URL);

        assertThat(byId).isPresent();
        assertThat(bySlug).isPresent();
        assertThat(byId.get().spPrivateKeyPem()).isEqualTo(bySlug.get().spPrivateKeyPem());

        // Cryptographically verify SP certificate & decrypted private key match
        X509Certificate spCert = SamlSpKeystoreService.parseX509Certificate(byId.get().view().spX509CertPem());
        PrivateKey spPrivateKey = SamlSpKeystoreService.parsePrivateKeyPem(byId.get().spPrivateKeyPem());
        spCert.verify(spCert.getPublicKey());
        assertKeypairMatches(spPrivateKey, spCert);

        // Tenant-bound AAD must refuse decryption under a different district slug
        byte[] rawCiphertext = repository.findById(ds, saved.id()).orElseThrow().spPrivateKeyCiphertext();
        assertThatThrownBy(() -> keystore.unsealPrivateKey("other-district", "okta-main", rawCiphertext))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rotateSpKeypairGeneratesDistinctCertificateAndUpdatesFingerprint() throws Exception {
        GeneratedSpKeypair idpPair = keystore.generateSpKeypair("external-idp", "rotate-test", "https://entra.test");
        SamlIdpView created = service.saveProvider(
                ds,
                DISTRICT_SLUG,
                adminUserId,
                new SaveSamlIdpRequest(
                        null,
                        "entra-rotate",
                        "Entra SAML",
                        "https://sts.windows.net/tenant-rotate/",
                        "https://login.microsoftonline.com/tenant-rotate/saml2",
                        null,
                        idpPair.spX509CertPem(),
                        SamlIdpModels.DEFAULT_NAME_ID_FORMAT,
                        "http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress",
                        null,
                        true,
                        true,
                        false,
                        "oakridge.edu",
                        true),
                PUBLIC_BASE_URL);

        String originalFingerprint = created.spKeyFingerprintSha256();
        String originalCertPem = created.spX509CertPem();

        SamlIdpView rotated = service.rotateSpKeypair(ds, DISTRICT_SLUG, adminUserId, created.id(), PUBLIC_BASE_URL);
        assertThat(rotated.spKeyFingerprintSha256()).isNotEqualTo(originalFingerprint);
        assertThat(rotated.spX509CertPem()).isNotEqualTo(originalCertPem);
        assertThat(rotated.spEntityId()).isEqualTo(created.spEntityId());

        SamlIdpRuntimeConfig runtime = service
                .loadRuntimeByRegistrationId(ds, DISTRICT_SLUG, rotated.registrationId(), PUBLIC_BASE_URL)
                .orElseThrow();
        X509Certificate rotatedCert = SamlSpKeystoreService.parseX509Certificate(runtime.view().spX509CertPem());
        PrivateKey rotatedKey = SamlSpKeystoreService.parsePrivateKeyPem(runtime.spPrivateKeyPem());
        assertKeypairMatches(rotatedKey, rotatedCert);
    }

    @Test
    void xxePayloadInIdpMetadataXmlIsRejected() {
        String xxeXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <md:EntityDescriptor xmlns:md="urn:oasis:names:tc:SAML:2.0:metadata" entityID="&xxe;">
                  <md:IDPSSODescriptor protocolSupportEnumeration="urn:oasis:names:tc:SAML:2.0:protocol"/>
                </md:EntityDescriptor>
                """;

        assertThatThrownBy(() -> service.parseIdpMetadataXml(xxeXml))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid or unsafe SAML IdP metadata XML");
    }

    @Test
    void unprivilegedUserIsDeniedSaveRotateAndToggle() {
        GeneratedSpKeypair idpPair = keystore.generateSpKeypair("external-idp", "rbac", "https://idp.rbac.test");
        SaveSamlIdpRequest req = new SaveSamlIdpRequest(
                null,
                "blocked-slug",
                "Blocked SAML",
                "https://idp.rbac.test/entity",
                "https://idp.rbac.test/sso",
                null,
                idpPair.spX509CertPem(),
                null,
                null,
                null,
                true,
                true,
                true,
                null,
                false);

        assertThatThrownBy(() -> service.saveProvider(ds, DISTRICT_SLUG, teacherUserId, req, PUBLIC_BASE_URL))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.rotateSpKeypair(ds, DISTRICT_SLUG, teacherUserId, 1L, PUBLIC_BASE_URL))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.setEnabled(ds, teacherUserId, 1L, true))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void authIdentityRepositorySupportsSamlLinkLookupRecordSignInAndEmailOtpBlock() {
        String idpEntityId = "https://idp.oakridge.edu/saml2/link-test";
        String nameId = "counselor@oakridge.edu";

        assertThat(identities.findActiveUserBySamlSubject(ds, idpEntityId, nameId)).isEmpty();

        identities.linkSamlSubject(ds, staffEmailUserId, idpEntityId, nameId, "counselor@oakridge.edu");
        // Idempotent duplicate link must not throw
        identities.linkSamlSubject(ds, staffEmailUserId, idpEntityId, nameId, "counselor@oakridge.edu");

        Optional<DirectoryUser> found = identities.findActiveUserBySamlSubject(ds, idpEntityId, nameId);
        assertThat(found).isPresent();
        assertThat(found.get().id()).isEqualTo(staffEmailUserId);
        assertThat(found.get().email()).isEqualTo("counselor@oakridge.edu");

        identities.recordSignIn(ds, staffEmailUserId, AuthMethod.SAML, idpEntityId, nameId, "counselor@oakridge.edu");
        assertThat(identities.isEmailOtpForbidden(ds, staffEmailUserId, "counselor@oakridge.edu")).isTrue();
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static void assertKeypairMatches(PrivateKey privateKey, X509Certificate cert) throws Exception {
        byte[] challenge = "hydrogen-saml-sp-keypair-check".getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(privateKey);
        signer.update(challenge);
        byte[] sig = signer.sign();

        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(cert.getPublicKey());
        verifier.update(challenge);
        assertThat(verifier.verify(sig)).isTrue();
    }

    private static String stripPemFraming(String pem) {
        return pem.replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "")
                .replaceAll("\\s+", "");
    }

    private static long insertUser(String email, String displayName) {
        return jdbc.sql("""
                        INSERT INTO dbo.users (email, display_name, status)
                        VALUES (?, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(email, displayName)
                .query(Long.class)
                .single();
    }

    private static void assignRole(long userId, String roleKey) {
        jdbc.sql("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, NULL, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                        """)
                .params(userId, roleKey)
                .update();
    }
}
