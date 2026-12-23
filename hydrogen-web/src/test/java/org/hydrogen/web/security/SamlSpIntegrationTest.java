package org.hydrogen.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;
import javax.sql.DataSource;
import javax.xml.XMLConstants;
import javax.xml.crypto.dsig.CanonicalizationMethod;
import javax.xml.crypto.dsig.DigestMethod;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.SignatureMethod;
import javax.xml.crypto.dsig.SignedInfo;
import javax.xml.crypto.dsig.Transform;
import javax.xml.crypto.dsig.XMLSignature;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMSignContext;
import javax.xml.crypto.dsig.keyinfo.KeyInfo;
import javax.xml.crypto.dsig.keyinfo.KeyInfoFactory;
import javax.xml.crypto.dsig.keyinfo.X509Data;
import javax.xml.crypto.dsig.spec.C14NMethodParameterSpec;
import javax.xml.crypto.dsig.spec.TransformParameterSpec;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.auth.saml.SamlIdpConfigService;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpView;
import org.hydrogen.domain.auth.saml.SamlIdpRepository;
import org.hydrogen.domain.auth.saml.SamlSpKeystoreService;
import org.hydrogen.domain.auth.saml.SamlSpKeystoreService.GeneratedSpKeypair;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.saml.DistrictSamlController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Controller;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

/**
 * End-to-end live SQL Server integration tests for Wave 3 T1-06 Track 6B (Multi-Tenant SAML 2.0 Service Provider):
 * <ul>
 *   <li>SP metadata XML publishing ({@code GET /saml2/service-provider-metadata/{registrationId}}) and
 *       {@code /sign-in} SAML button rendering;</li>
 *   <li>SP-initiated AuthnRequest + signed SAML 2.0 Response/Assertion verification -&gt; {@link HydrogenAuthentication}
 *       with {@code AuthMethod.SAML} and {@code dbo.auth_identities} persistence;</li>
 *   <li>Tampered XML signature rejection and {@code requireSignedResponses} enforcement;</li>
 *   <li>Strict cross-tenant isolation (District B cannot read District A metadata or accept District A assertions);</li>
 *   <li>{@code allowStudentPortalSso} enforcement (blocks student-only account when disabled, allows SIS ID match
 *       when enabled);</li>
 *   <li>{@code /district/security/saml} RBAC (403 for non-admin), SP certificate rotation, enable/disable toggle,
 *       strict CSP &amp; UI hygiene, and {@link AccessLogRouteSweep}.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = SamlSpIntegrationTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.roles=web",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class SamlSpIntegrationTest {

    private static final String HOST_A = "saml-a.test";
    private static final String HOST_B = "saml-b.test";
    private static final String BASE_A = "https://" + HOST_A;
    private static final String IDP_ENTITY_ID = "https://idp.district-a.edu/saml2";
    private static final String IDP_SSO_URL = "https://idp.district-a.edu/sso/saml";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "abcdef0123456789abcdef0123456789".getBytes(StandardCharsets.US_ASCII));

    private static final Pattern H1_PATTERN = Pattern.compile("<h1\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_STYLE_PATTERN = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_PATTERN = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern SVG_PATTERN = Pattern.compile("<svg\\b", Pattern.CASE_INSENSITIVE);
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy",
            "Aeries", "Metro", "SharePoint", "Office", "Windows");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbA;
    private static String dbB;
    private static String dbOps;
    private static TenantPoolManager testPools;
    private static com.zaxxer.hikari.HikariDataSource testOpsPool;

    private static X509Certificate idpCert;
    private static PrivateKey idpPrivateKey;
    private static String idpCertPem;
    private static String idpMetadataXml;

    @Value("${local.server.port}")
    int port;

    @Autowired
    SamlIdpConfigService samlService;

    @Autowired
    TenantPoolManager pools;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpAll() throws Exception {
        dbA = SharedSqlServer.createDatabase("saml_sp_a");
        dbB = SharedSqlServer.createDatabase("saml_sp_b");
        dbOps = SharedSqlServer.createDatabase("saml_sp_ops");

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(districtA(), districtB()), 2);
        migrator.migrateOps(new DriverManagerDataSource(
                jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        seedDistrict(dbA, "saml-a", "SAML Alpha District", "saml-a.test", "STU-8801");
        seedDistrict(dbB, "saml-b", "SAML Beta District", "saml-b.test", "STU-9901");

        SamlSpKeystoreService testIdpKeys = new SamlSpKeystoreService(AuthSecrets.fromBase64(MASTER_KEY));
        GeneratedSpKeypair generated = testIdpKeys.generateSpKeypair("test-idp", "idp-signing", IDP_ENTITY_ID);
        idpCertPem = generated.spX509CertPem();
        idpCert = SamlSpKeystoreService.parseX509Certificate(idpCertPem);
        idpPrivateKey = SamlSpKeystoreService.parsePrivateKeyPem(generated.spPrivateKeyPem());
        idpMetadataXml = buildIdpMetadataXml(IDP_ENTITY_ID, IDP_SSO_URL, idpCertPem);
    }

    @AfterAll
    static void tearDownAll() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        if (testOpsPool != null) {
            testOpsPool.close();
            testOpsPool = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbA);
        SharedSqlServer.dropDatabaseQuietly(dbB);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @BeforeEach
    void resetSamlState() throws SQLException {
        execute(dbA, """
                DELETE FROM dbo.saml_identity_providers;
                DELETE FROM dbo.auth_identities WHERE provider = N'saml';
                """);
        execute(dbB, """
                DELETE FROM dbo.saml_identity_providers;
                DELETE FROM dbo.auth_identities WHERE provider = N'saml';
                """);
    }

    @Test
    void validSignedAssertionAuthenticatesStaffAndPublishesSpMetadataAndSignInButton() throws Exception {
        Browser admin = signedInViaOtp(HOST_A, "admin@saml-a.test");
        SamlIdpView provider = createEnabledProviderViaAdminUi(admin, HOST_A, true, true, true, "sis_id");

        // 1. /sign-in renders the enabled SAML provider button pointing to /saml2/authenticate/saml-<id>.
        Browser anon = new Browser(HOST_A);
        HttpResponse<String> signIn = anon.get("/sign-in");
        assertThat(signIn.statusCode()).isEqualTo(200);
        assertThat(signIn.body())
                .contains("District SAML Sign-In")
                .contains(provider.signInPath());

        // 2. SP metadata XML is publicly served with EntityDescriptor, ACS URL, NameIDFormat, and SP X.509 cert.
        HttpResponse<String> metadataResp = anon.get(provider.spMetadataPath());
        assertThat(metadataResp.statusCode()).isEqualTo(200);
        assertThat(metadataResp.headers().firstValue("Content-Type").orElse(""))
                .contains("samlmetadata+xml");
        assertThat(metadataResp.body())
                .contains("EntityDescriptor")
                .contains(provider.spEntityId())
                .contains(BASE_A + provider.acsPath())
                .contains(provider.nameIdFormat())
                .contains("X509Certificate");

        // 3. SP-initiated AuthnRequest redirect.
        Browser staffBrowser = new Browser(HOST_A);
        HttpResponse<String> authStart = staffBrowser.get(provider.signInPath());
        assertThat(authStart.statusCode()).isEqualTo(302);
        String redirectLocation = authStart.headers().firstValue("Location").orElseThrow();
        assertThat(redirectLocation).startsWith(IDP_SSO_URL);
        Map<String, String> params = queryParams(redirectLocation);
        assertThat(params).containsKey("SAMLRequest");
        String authnRequestId = extractAuthnRequestId(params.get("SAMLRequest"));
        String relayState = params.get("RelayState");

        // 4. Signed SAML 2.0 Response + Assertion posted to ACS (CSRF-exempt).
        String samlResponseXml = buildSignedSamlResponse(
                IDP_ENTITY_ID,
                provider.spEntityId(),
                BASE_A + provider.acsPath(),
                authnRequestId,
                "teacher-nameid-01",
                "teacher@saml-a.test",
                null,
                true,
                true,
                idpPrivateKey,
                idpCert);
        Map<String, String> acsForm = new LinkedHashMap<>();
        acsForm.put("SAMLResponse", Base64.getEncoder().encodeToString(samlResponseXml.getBytes(StandardCharsets.UTF_8)));
        if (relayState != null) {
            acsForm.put("RelayState", relayState);
        }

        HttpResponse<String> acsResp = staffBrowser.post(provider.acsPath(), acsForm);
        assertThat(acsResp.statusCode()).isEqualTo(302);
        assertThat(acsResp.headers().firstValue("Location").orElse("")).endsWith("/");

        // 5. HydrogenAuthentication is established with AuthMethod.SAML and recorded in dbo.auth_identities.
        HttpResponse<String> me = staffBrowser.get("/test-saml/me");
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(me.body()).isEqualTo("teacher@saml-a.test|SAML");

        assertThat(countSamlIdentities(dbA, IDP_ENTITY_ID, "teacher-nameid-01")).isEqualTo(1);
    }

    @Test
    void tamperedSignatureAndUnsignedResponseAreRejected() throws Exception {
        Browser admin = signedInViaOtp(HOST_A, "admin@saml-a.test");
        SamlIdpView provider = createEnabledProviderViaAdminUi(admin, HOST_A, true, true, true, "sis_id");

        // 1. Tamper with the NameID after signing -> XML-DSig verification fails.
        String validXml = buildSignedSamlResponse(
                IDP_ENTITY_ID,
                provider.spEntityId(),
                BASE_A + provider.acsPath(),
                null,
                "teacher@saml-a.test",
                "teacher@saml-a.test",
                null,
                true,
                true,
                idpPrivateKey,
                idpCert);
        String tamperedXml = validXml.replace("teacher@saml-a.test", "admin@saml-a.test");

        Browser attacker = new Browser(HOST_A);
        HttpResponse<String> tamperedResp = attacker.post(provider.acsPath(), Map.of(
                "SAMLResponse", Base64.getEncoder().encodeToString(tamperedXml.getBytes(StandardCharsets.UTF_8))));
        assertThat(tamperedResp.statusCode()).isEqualTo(302);
        assertThat(tamperedResp.headers().firstValue("Location").orElse("")).contains("/sign-in?error=saml");

        HttpResponse<String> unauthMe = attacker.get("/test-saml/me");
        assertThat(unauthMe.statusCode()).isNotEqualTo(200);

        // 2. Unsigned Response with signed Assertion while requireSignedResponses = true -> rejected.
        String unsignedResponseXml = buildSignedSamlResponse(
                IDP_ENTITY_ID,
                provider.spEntityId(),
                BASE_A + provider.acsPath(),
                null,
                "teacher@saml-a.test",
                "teacher@saml-a.test",
                null,
                false,
                true,
                idpPrivateKey,
                idpCert);
        Browser unsignedBrowser = new Browser(HOST_A);
        HttpResponse<String> unsignedResp = unsignedBrowser.post(provider.acsPath(), Map.of(
                "SAMLResponse", Base64.getEncoder().encodeToString(unsignedResponseXml.getBytes(StandardCharsets.UTF_8))));
        assertThat(unsignedResp.statusCode()).isEqualTo(302);
        assertThat(unsignedResp.headers().firstValue("Location").orElse("")).contains("/sign-in?error=saml");
        assertThat(unsignedBrowser.get("/test-saml/me").statusCode()).isNotEqualTo(200);
    }

    @Test
    void crossTenantIsolationPreventsMetadataLeakAndCrossDistrictSignIn() throws Exception {
        Browser admin = signedInViaOtp(HOST_A, "admin@saml-a.test");
        SamlIdpView providerA = createEnabledProviderViaAdminUi(admin, HOST_A, true, true, true, "sis_id");

        // District B has no SAML provider: requesting District A's registrationId must never leak metadata.
        Browser browserB = new Browser(HOST_B);
        HttpResponse<String> crossMeta = browserB.get(providerA.spMetadataPath());
        assertThat(crossMeta.statusCode()).isIn(401, 404);
        assertThat(crossMeta.body()).doesNotContain(providerA.spEntityId());

        // Posting a validly signed District A assertion to District B's host must be refused.
        String xmlForA = buildSignedSamlResponse(
                IDP_ENTITY_ID,
                providerA.spEntityId(),
                BASE_A + providerA.acsPath(),
                null,
                "teacher@saml-a.test",
                "teacher@saml-a.test",
                null,
                true,
                true,
                idpPrivateKey,
                idpCert);
        HttpResponse<String> crossAcs = browserB.post(providerA.acsPath(), Map.of(
                "SAMLResponse", Base64.getEncoder().encodeToString(xmlForA.getBytes(StandardCharsets.UTF_8))));
        assertThat(crossAcs.statusCode()).isIn(302, 401, 404);
        assertThat(browserB.get("/test-saml/me").statusCode()).isNotEqualTo(200);
    }

    @Test
    void disabledStudentPortalSsoBlocksStudentAndEnabledAllowsSisIdMatch() throws Exception {
        // Sign in as admin before enabling SAML (once SAML is enabled, staff OTP is intentionally forbidden).
        Browser admin = signedInViaOtp(HOST_A, "admin@saml-a.test");
        // Configure with allowStudentPortalSso = false and sisIdAttributeName = "sis_id".
        SamlIdpView provider = createEnabledProviderViaAdminUi(admin, HOST_A, true, true, false, "sis_id");

        String studentXml = buildSignedSamlResponse(
                IDP_ENTITY_ID,
                provider.spEntityId(),
                BASE_A + provider.acsPath(),
                null,
                "student-opaque-8801",
                null,
                "STU-8801",
                true,
                true,
                idpPrivateKey,
                idpCert);

        Browser studentBlocked = new Browser(HOST_A);
        HttpResponse<String> blockedResp = studentBlocked.post(provider.acsPath(), Map.of(
                "SAMLResponse", Base64.getEncoder().encodeToString(studentXml.getBytes(StandardCharsets.UTF_8))));
        assertThat(blockedResp.statusCode()).isEqualTo(302);
        assertThat(blockedResp.headers().firstValue("Location").orElse("")).contains("/sign-in?error=saml");
        assertThat(studentBlocked.get("/test-saml/me").statusCode()).isNotEqualTo(200);

        // Now enable student portal SSO using the active admin session and re-test with a fresh signed assertion.
        String csrf = admin.csrfToken();
        HttpResponse<String> updated = admin.post("/district/security/saml", Map.ofEntries(
                Map.entry("_csrf", csrf),
                Map.entry("id", String.valueOf(provider.id())),
                Map.entry("registrationSlug", provider.registrationSlug()),
                Map.entry("displayName", provider.displayName()),
                Map.entry("idpEntityId", IDP_ENTITY_ID),
                Map.entry("idpSsoUrl", IDP_SSO_URL),
                Map.entry("idpX509CertPem", idpCertPem),
                Map.entry("emailAttributeName", "email"),
                Map.entry("sisIdAttributeName", "sis_id"),
                Map.entry("wantAssertionsSigned", "true"),
                Map.entry("requireSignedResponses", "true"),
                Map.entry("allowStudentPortalSso", "true"),
                Map.entry("enabled", "true")));
        assertThat(updated.statusCode()).isEqualTo(303);

        String allowedStudentXml = buildSignedSamlResponse(
                IDP_ENTITY_ID,
                provider.spEntityId(),
                BASE_A + provider.acsPath(),
                null,
                "student-opaque-8801",
                null,
                "STU-8801",
                true,
                true,
                idpPrivateKey,
                idpCert);
        Browser studentAllowed = new Browser(HOST_A);
        HttpResponse<String> allowedResp = studentAllowed.post(provider.acsPath(), Map.of(
                "SAMLResponse", Base64.getEncoder().encodeToString(allowedStudentXml.getBytes(StandardCharsets.UTF_8))));
        assertThat(allowedResp.statusCode()).isEqualTo(302);
        assertThat(allowedResp.headers().firstValue("Location").orElse("")).endsWith("/");

        HttpResponse<String> studentMe = studentAllowed.get("/test-saml/me");
        assertThat(studentMe.statusCode()).isEqualTo(200);
        assertThat(studentMe.body()).isEqualTo("student8801@saml-a.test|SAML");
    }

    @Test
    void adminUiEnforcesRbacCspRotationToggleAndRouteSweep() throws Exception {
        // 1. Non-admin teacher is forbidden on /district/security/saml (sign in both before SAML is enabled).
        Browser teacher = signedInViaOtp(HOST_A, "teacher@saml-a.test");
        Browser admin = signedInViaOtp(HOST_A, "admin@saml-a.test");
        assertThat(teacher.get("/district/security/saml").statusCode()).isEqualTo(403);
        String teacherCsrf = teacher.csrfToken();
        assertThat(teacher.post("/district/security/saml", Map.of(
                "_csrf", teacherCsrf,
                "displayName", "Unauthorized IdP")).statusCode()).isEqualTo(403);

        // 2. Admin creates provider, loads UI, and verifies strict headers, CSP, single H1, and copy hygiene.
        SamlIdpView created = createEnabledProviderViaAdminUi(admin, HOST_A, true, true, true, "sis_id");
        HttpResponse<String> page = admin.get("/district/security/saml");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.headers().firstValue("Cache-Control").orElse("")).contains("private").contains("no-store");
        assertThat(page.headers().firstValue("Vary").orElse("")).contains("Cookie");
        assertThat(page.headers().firstValue("Content-Security-Policy").orElse("")).contains("nonce-");

        String html = page.body();
        assertThat(countMatches(H1_PATTERN, html)).isEqualTo(1);
        assertThat(INLINE_STYLE_PATTERN.matcher(html).find()).isFalse();
        assertThat(INLINE_EVENT_PATTERN.matcher(html).find()).isFalse();
        assertThat(SVG_PATTERN.matcher(html).find()).isFalse();
        for (String banned : BANNED_WORDS) {
            assertThat(html).doesNotContainIgnoringCase(banned);
        }

        // 3. Rotate SP signing certificate and confirm fingerprint + SP metadata XML update immediately.
        String oldFingerprint = created.spKeyFingerprintSha256();
        String oldCertBody = stripPemEnvelope(created.spX509CertPem());
        String csrf = admin.csrfToken();
        HttpResponse<String> rotatedResp = admin.post(
                "/district/security/saml/" + created.id() + "/rotate-cert",
                Map.of("_csrf", csrf));
        assertThat(rotatedResp.statusCode()).isEqualTo(303);
        assertThat(rotatedResp.headers().firstValue("Location")).hasValue("/district/security/saml?notice=rotated");

        SamlIdpView afterRotation = samlService.findProvider(districtDs(districtA()), created.id()).orElseThrow();
        assertThat(afterRotation.spKeyFingerprintSha256()).isNotEqualTo(oldFingerprint);

        HttpResponse<String> refreshedMeta = new Browser(HOST_A).get(afterRotation.spMetadataPath());
        assertThat(refreshedMeta.statusCode()).isEqualTo(200);
        String normalizedMeta = refreshedMeta.body().replaceAll("\\s+", "");
        assertThat(normalizedMeta)
                .contains(stripPemEnvelope(afterRotation.spX509CertPem()))
                .doesNotContain(oldCertBody);

        // 4. Disable provider and verify it disappears from /sign-in.
        HttpResponse<String> toggledResp = admin.post(
                "/district/security/saml/" + created.id() + "/toggle",
                Map.of("_csrf", csrf, "enabled", "false"));
        assertThat(toggledResp.statusCode()).isEqualTo(303);
        HttpResponse<String> signInAfterDisable = new Browser(HOST_A).get("/sign-in");
        assertThat(signInAfterDisable.statusCode()).isEqualTo(200);
        assertThat(signInAfterDisable.body()).doesNotContain(created.signInPath());

        // 5. AccessLogRouteSweep passes with zero violations.
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    // ---- Test Helpers ----------------------------------------------------------------------------------

    private SamlIdpView createEnabledProviderViaAdminUi(
            Browser admin,
            String host,
            boolean wantAssertionsSigned,
            boolean requireSignedResponses,
            boolean allowStudentPortalSso,
            String sisIdAttr) throws Exception {
        String csrf = admin.csrfToken();
        HttpResponse<String> saved = admin.post("/district/security/saml", Map.ofEntries(
                Map.entry("_csrf", csrf),
                Map.entry("displayName", "District SAML Sign-In"),
                Map.entry("registrationSlug", "district-idp"),
                Map.entry("idpMetadataXml", idpMetadataXml),
                Map.entry("emailAttributeName", "email"),
                Map.entry("sisIdAttributeName", sisIdAttr == null ? "" : sisIdAttr),
                Map.entry("wantAssertionsSigned", String.valueOf(wantAssertionsSigned)),
                Map.entry("requireSignedResponses", String.valueOf(requireSignedResponses)),
                Map.entry("allowStudentPortalSso", String.valueOf(allowStudentPortalSso)),
                Map.entry("enabled", "true")));
        assertThat(saved.statusCode()).isEqualTo(303);
        assertThat(saved.headers().firstValue("Location")).hasValue("/district/security/saml?notice=saved");

        DataSource ds = HOST_A.equals(host) ? districtDs(districtA()) : districtDs(districtB());
        List<SamlIdpView> providers = samlService.listProviders(ds);
        assertThat(providers).hasSize(1);
        return providers.getFirst();
    }

    private Browser signedInViaOtp(String host, String email) throws Exception {
        Browser browser = new Browser(host);
        HttpResponse<String> signInPage = browser.get("/sign-in");
        assertThat(signInPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrfFromHtml(signInPage.body());
        HttpResponse<String> reqCode = browser.post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(reqCode.statusCode()).isEqualTo(200);
        String code = OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        assertThat(code).isNotBlank();
        String verifyCsrf = extractCsrfFromHtml(reqCode.body());
        HttpResponse<String> verified = browser.post("/sign-in/email/verify", Map.of(
                "_csrf", verifyCsrf,
                "email", email,
                "code", code));
        assertThat(verified.statusCode()).isEqualTo(302);
        return browser;
    }

    private DataSource districtDs(TenantDescriptor tenant) {
        return pools.primaryFor(tenant);
    }

    private static int countMatches(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        int count = 0;
        while (m.find()) {
            count++;
        }
        return count;
    }

    private static String stripPemEnvelope(String pem) {
        return pem.replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "")
                .replaceAll("\\s+", "");
    }

    private static String extractCsrfFromHtml(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input present").isTrue();
        return m.group(1);
    }

    private static Map<String, String> queryParams(String url) {
        String query = URI.create(url).getRawQuery();
        Map<String, String> params = new LinkedHashMap<>();
        if (query == null || query.isBlank()) {
            return params;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                params.put(k, v);
            }
        }
        return params;
    }

    private static String extractAuthnRequestId(String encodedSamlRequest) throws Exception {
        byte[] compressed = Base64.getDecoder().decode(encodedSamlRequest);
        Inflater inflater = new Inflater(true);
        inflater.setInput(compressed);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        try {
            while (!inflater.finished()) {
                int count = inflater.inflate(buf);
                if (count == 0) {
                    break;
                }
                out.write(buf, 0, count);
            }
        } finally {
            inflater.end();
        }
        String xml = out.toString(StandardCharsets.UTF_8);
        Document doc = parseXml(xml);
        String id = doc.getDocumentElement().getAttribute("ID");
        assertThat(id).isNotBlank();
        return id;
    }

    private static String buildIdpMetadataXml(String entityId, String ssoUrl, String certPem) {
        String certBase64 = stripPemEnvelope(certPem);
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <md:EntityDescriptor xmlns:md="urn:oasis:names:tc:SAML:2.0:metadata"
                                     xmlns:ds="http://www.w3.org/2000/09/xmldsig#"
                                     entityID="%s">
                  <md:IDPSSODescriptor protocolSupportEnumeration="urn:oasis:names:tc:SAML:2.0:protocol">
                    <md:KeyDescriptor use="signing">
                      <ds:KeyInfo>
                        <ds:X509Data>
                          <ds:X509Certificate>%s</ds:X509Certificate>
                        </ds:X509Data>
                      </ds:KeyInfo>
                    </md:KeyDescriptor>
                    <md:NameIDFormat>urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress</md:NameIDFormat>
                    <md:SingleSignOnService Binding="urn:oasis:names:tc:SAML:2.0:bindings:HTTP-Redirect"
                                            Location="%s"/>
                  </md:IDPSSODescriptor>
                </md:EntityDescriptor>
                """.formatted(entityId, certBase64, ssoUrl);
    }

    /**
     * Builds a standards-compliant SAML 2.0 {@code <saml2p:Response>} with optional XML-DSig signatures on the
     * inner {@code <saml2:Assertion>} and outer {@code <saml2p:Response>}.
     */
    private static String buildSignedSamlResponse(
            String idpEntityId,
            String spEntityId,
            String destinationUrl,
            String inResponseTo,
            String nameId,
            String email,
            String sisId,
            boolean signResponse,
            boolean signAssertion,
            PrivateKey signingKey,
            X509Certificate signingCert) throws Exception {
        String responseId = "_resp_" + UUID.randomUUID().toString().replace("-", "");
        String assertionId = "_asrt_" + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String issueInstant = now.toString();
        String notBefore = now.minusSeconds(60).toString();
        String notOnOrAfter = now.plusSeconds(300).toString();

        String inResponseToAttr = (inResponseTo != null && !inResponseTo.isBlank())
                ? " InResponseTo=\"" + escapeXml(inResponseTo) + "\""
                : "";

        StringBuilder attrs = new StringBuilder();
        if (email != null && !email.isBlank()) {
            attrs.append("""
                    <saml2:Attribute Name="email" NameFormat="urn:oasis:names:tc:SAML:2.0:attrname-format:basic">
                      <saml2:AttributeValue>%s</saml2:AttributeValue>
                    </saml2:Attribute>
                    """.formatted(escapeXml(email)));
        }
        if (sisId != null && !sisId.isBlank()) {
            attrs.append("""
                    <saml2:Attribute Name="sis_id" NameFormat="urn:oasis:names:tc:SAML:2.0:attrname-format:basic">
                      <saml2:AttributeValue>%s</saml2:AttributeValue>
                    </saml2:Attribute>
                    """.formatted(escapeXml(sisId)));
        }
        String attributeStatement = attrs.isEmpty()
                ? ""
                : "<saml2:AttributeStatement>" + attrs + "</saml2:AttributeStatement>";

        String rawXml = """
                <saml2p:Response xmlns:saml2p="urn:oasis:names:tc:SAML:2.0:protocol"
                                 xmlns:saml2="urn:oasis:names:tc:SAML:2.0:assertion"
                                 ID="%s"
                                 Version="2.0"
                                 IssueInstant="%s"
                                 Destination="%s"%s>
                  <saml2:Issuer>%s</saml2:Issuer>
                  <saml2p:Status>
                    <saml2p:StatusCode Value="urn:oasis:names:tc:SAML:2.0:status:Success"/>
                  </saml2p:Status>
                  <saml2:Assertion ID="%s" Version="2.0" IssueInstant="%s">
                    <saml2:Issuer>%s</saml2:Issuer>
                    <saml2:Subject>
                      <saml2:NameID Format="urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress">%s</saml2:NameID>
                      <saml2:SubjectConfirmation Method="urn:oasis:names:tc:SAML:2.0:cm:bearer">
                        <saml2:SubjectConfirmationData NotOnOrAfter="%s" Recipient="%s"%s/>
                      </saml2:SubjectConfirmation>
                    </saml2:Subject>
                    <saml2:Conditions NotBefore="%s" NotOnOrAfter="%s">
                      <saml2:AudienceRestriction>
                        <saml2:Audience>%s</saml2:Audience>
                      </saml2:AudienceRestriction>
                    </saml2:Conditions>
                    <saml2:AuthnStatement AuthnInstant="%s">
                      <saml2:AuthnContext>
                        <saml2:AuthnContextClassRef>urn:oasis:names:tc:SAML:2.0:ac:classes:PasswordProtectedTransport</saml2:AuthnContextClassRef>
                      </saml2:AuthnContext>
                    </saml2:AuthnStatement>
                    %s
                  </saml2:Assertion>
                </saml2p:Response>
                """.formatted(
                responseId,
                issueInstant,
                escapeXml(destinationUrl),
                inResponseToAttr,
                escapeXml(idpEntityId),
                assertionId,
                issueInstant,
                escapeXml(idpEntityId),
                escapeXml(nameId),
                notOnOrAfter,
                escapeXml(destinationUrl),
                inResponseToAttr,
                notBefore,
                notOnOrAfter,
                escapeXml(spEntityId),
                issueInstant,
                attributeStatement);

        Document doc = parseXml(rawXml);
        Element responseEl = doc.getDocumentElement();
        responseEl.setIdAttribute("ID", true);
        Element assertionEl = (Element) doc.getElementsByTagNameNS("urn:oasis:names:tc:SAML:2.0:assertion", "Assertion").item(0);
        assertionEl.setIdAttribute("ID", true);

        if (signAssertion) {
            signElementAfterIssuer(assertionEl, assertionId, signingKey, signingCert);
        }
        if (signResponse) {
            signElementAfterIssuer(responseEl, responseId, signingKey, signingCert);
        }

        TransformerFactory tf = TransformerFactory.newInstance();
        tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        Transformer transformer = tf.newTransformer();
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no");
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        StringWriter writer = new StringWriter();
        transformer.transform(new DOMSource(doc), new StreamResult(writer));
        return writer.toString();
    }

    private static void signElementAfterIssuer(
            Element target,
            String id,
            PrivateKey privateKey,
            X509Certificate cert) throws Exception {
        XMLSignatureFactory fac = XMLSignatureFactory.getInstance("DOM");
        Reference ref = fac.newReference(
                "#" + id,
                fac.newDigestMethod(DigestMethod.SHA256, null),
                List.of(
                        fac.newTransform(Transform.ENVELOPED, (TransformParameterSpec) null),
                        fac.newTransform(CanonicalizationMethod.EXCLUSIVE, (TransformParameterSpec) null)),
                null,
                null);
        SignedInfo signedInfo = fac.newSignedInfo(
                fac.newCanonicalizationMethod(CanonicalizationMethod.EXCLUSIVE, (C14NMethodParameterSpec) null),
                fac.newSignatureMethod(SignatureMethod.RSA_SHA256, null),
                Collections.singletonList(ref));

        KeyInfoFactory kif = fac.getKeyInfoFactory();
        X509Data x509Data = kif.newX509Data(Collections.singletonList(cert));
        KeyInfo keyInfo = kif.newKeyInfo(Collections.singletonList(x509Data));

        Node insertBefore = null;
        for (Node child = target.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element el && "Issuer".equals(el.getLocalName())) {
                insertBefore = child.getNextSibling();
                break;
            }
        }
        DOMSignContext dsc = insertBefore != null
                ? new DOMSignContext(privateKey, target, insertBefore)
                : new DOMSignContext(privateKey, target);
        dsc.setDefaultNamespacePrefix("ds");

        XMLSignature signature = fac.newXMLSignature(signedInfo, keyInfo);
        signature.sign(dsc);
    }

    private static Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return dbf.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    }

    private static String escapeXml(String value) {
        return value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static void seedDistrict(String database, String slug, String name, String domain, String sisId)
            throws SQLException {
        execute(database, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'%s', N'%s');
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Maple High School');
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'admin@%s', N'Alex Admin'),
                    (N'teacher@%s', N'Taylor Teacher'),
                    (N'student8801@%s', N'Sam Student');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, NULL FROM dbo.users u, dbo.roles r
                    WHERE u.email = N'admin@%s' AND r.role_key = N'district_admin';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'teacher@%s' AND r.role_key = N'teacher' AND s.name = N'Maple High School';
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                    SELECT s.id, N'%s', N'Sam', N'Student', N'10', N'active'
                    FROM dbo.schools s WHERE s.name = N'Maple High School';
                INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id)
                    SELECT st.id, u.id, N'student8801@%s', 1, adm.id
                    FROM dbo.students st, dbo.users u, dbo.users adm
                    WHERE st.sis_id = N'%s'
                      AND u.email = N'student8801@%s'
                      AND adm.email = N'admin@%s';
                UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1;
                """.formatted(
                slug, name, domain, domain, domain, domain, domain, sisId, domain, sisId, domain, domain));
    }

    private static int countSamlIdentities(String database, String issuer, String subject) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                        jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                var ps = conn.prepareStatement("""
                        SELECT COUNT(*)
                          FROM dbo.auth_identities
                         WHERE provider = N'saml'
                           AND issuer = ?
                           AND subject = ?
                           AND last_sign_in_at IS NOT NULL
                        """)) {
            ps.setString(1, issuer);
            ps.setString(2, subject);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                        jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static TenantDescriptor districtA() {
        return new TenantDescriptor(
                "saml-a",
                "SAML Alpha District",
                Set.of(HOST_A),
                jdbcUrl(dbA),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }

    private static TenantDescriptor districtB() {
        return new TenantDescriptor(
                "saml-b",
                "SAML Beta District",
                Set.of(HOST_B),
                jdbcUrl(dbB),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }

    private final class Browser {
        private final String host;
        private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        Browser(String host) {
            this.host = host;
        }

        String csrfToken() throws Exception {
            HttpResponse<String> resp = get("/test-saml/csrf");
            assertThat(resp.statusCode()).isEqualTo(200);
            return resp.body().trim();
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("X-Forwarded-Proto", "https")
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html, application/samlmetadata+xml, text/plain, */*");
            applyCookies(b);
            HttpResponse<String> resp = client.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (var entry : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
            }
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("X-Forwarded-Proto", "https")
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded");
            applyCookies(b);
            HttpResponse<String> resp = client.send(
                    b.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void applyCookies(HttpRequest.Builder b) {
            if (cookies.isEmpty()) {
                return;
            }
            StringBuilder header = new StringBuilder();
            cookies.forEach((k, v) -> {
                if (!header.isEmpty()) {
                    header.append("; ");
                }
                header.append(k).append('=').append(v);
            });
            b.header("Cookie", header.toString());
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty()) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    // ---- Test Application ------------------------------------------------------------------------------

    @Controller
    @NonStudentEndpoint(reason = "SAML 2.0 SP integration test endpoints")
    static class TestEndpoints {

        @GetMapping(value = "/test-saml/me", produces = MediaType.TEXT_PLAIN_VALUE)
        @NonStudentEndpoint(reason = "Return current signed-in user email and auth method for SAML test")
        @ResponseBody
        String me() {
            AuthUser user = TemplateSecurity.currentUser();
            return user == null ? "" : user.email() + "|" + user.method().name();
        }

        @GetMapping(value = "/test-saml/csrf", produces = MediaType.TEXT_PLAIN_VALUE)
        @NonStudentEndpoint(reason = "Return current CSRF token for SAML test")
        @ResponseBody
        String csrf() {
            TemplateSecurity.Csrf token = TemplateSecurity.csrf();
            return token == null ? "" : token.token();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        SamlIdpRepository.class,
        SamlSpKeystoreService.class,
        SamlIdpConfigService.class,
        DistrictSamlController.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class,
        TestEndpoints.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(districtA(), districtB());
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
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean(destroyMethod = "close")
        com.zaxxer.hikari.HikariDataSource opsPool() {
            com.zaxxer.hikari.HikariConfig config = new com.zaxxer.hikari.HikariConfig();
            config.setJdbcUrl(jdbcUrl(dbOps));
            config.setUsername(SharedSqlServer.username());
            config.setPassword(SharedSqlServer.password());
            config.setMaximumPoolSize(4);
            testOpsPool = new com.zaxxer.hikari.HikariDataSource(config);
            return testOpsPool;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider(com.zaxxer.hikari.HikariDataSource opsPool) {
            return OpsDataSourceProvider.multi(opsPool);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (districtSlug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
