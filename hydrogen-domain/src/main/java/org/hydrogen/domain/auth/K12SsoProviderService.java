package org.hydrogen.domain.auth;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.auth.DistrictOidcConfigRepository.ProviderWrite;
import org.hydrogen.domain.auth.DistrictOidcConfigRepository.StoredProviderRow;
import org.hydrogen.domain.auth.K12SsoModels.ConnectionTestResult;
import org.hydrogen.domain.auth.K12SsoModels.K12AuthStart;
import org.hydrogen.domain.auth.K12SsoModels.K12VerifiedIdentity;
import org.hydrogen.domain.auth.K12SsoModels.ProviderAdminView;
import org.hydrogen.domain.auth.K12SsoModels.ProviderPreset;
import org.hydrogen.domain.auth.K12SsoModels.SaveProviderRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * District administration and K-12 OAuth2 portal SSO service covering RapidIdentity, ClassLink, Clever,
 * Google Workspace, Microsoft Entra ID, and generic OIDC identity providers ({@code V077}).
 */
@Service
public class K12SsoProviderService {

    public static final String PROVIDER_RAPIDIDENTITY = "rapididentity";
    public static final String PROVIDER_CLASSLINK = "classlink";
    public static final String PROVIDER_CLEVER = "clever";
    public static final String PROVIDER_GOOGLE = "google";
    public static final String PROVIDER_ENTRA = "entra";
    public static final String PROVIDER_WORKOS = "workos";
    public static final String PROVIDER_GENERIC = "generic";

    private static final Set<String> VALID_PROVIDERS = Set.of(
            PROVIDER_ENTRA,
            PROVIDER_GOOGLE,
            PROVIDER_WORKOS,
            PROVIDER_RAPIDIDENTITY,
            PROVIDER_CLASSLINK,
            PROVIDER_CLEVER,
            PROVIDER_GENERIC);

    private static final String CLASSLINK_DEFAULT_ISSUER = "https://launchpad.classlink.com";
    private static final String CLASSLINK_DEFAULT_AUTH = "https://launchpad.classlink.com/oauth2/v2/auth";
    private static final String CLASSLINK_DEFAULT_TOKEN = "https://launchpad.classlink.com/oauth2/v2/token";
    private static final String CLASSLINK_DEFAULT_USERINFO = "https://nodeapi.classlink.com/v2/my/info";
    private static final String CLASSLINK_DEFAULT_SCOPES = "profile full";
    private static final String CLASSLINK_DEFAULT_SIS_CLAIM = "SourcedId";

    private static final String CLEVER_DEFAULT_ISSUER = "https://clever.com";
    private static final String CLEVER_DEFAULT_AUTH = "https://clever.com/oauth/authorize";
    private static final String CLEVER_DEFAULT_TOKEN = "https://clever.com/oauth/tokens";
    private static final String CLEVER_DEFAULT_USERINFO = "https://api.clever.com/v3.0/me";
    private static final String CLEVER_DEFAULT_SCOPES = "read:user_id";
    private static final String CLEVER_DEFAULT_SIS_CLAIM = "sis_id";

    private static final String RAPIDIDENTITY_DEFAULT_SCOPES = "openid profile email";
    private static final String RAPIDIDENTITY_DEFAULT_SIS_CLAIM = "sis_id";
    private static final String DEFAULT_OIDC_SCOPES = "openid profile email";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(4);

    private static final Logger log = LoggerFactory.getLogger(K12SsoProviderService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final List<ProviderPreset> PRESETS = List.of(
            new ProviderPreset(
                    PROVIDER_RAPIDIDENTITY,
                    "RapidIdentity",
                    "OIDC 1.0 + PKCE",
                    "Sign in with RapidIdentity",
                    "https://<tenant>.rapididentity.com/idp/oidc",
                    "",
                    "",
                    "",
                    RAPIDIDENTITY_DEFAULT_SCOPES,
                    RAPIDIDENTITY_DEFAULT_SIS_CLAIM,
                    "District-hosted OpenID Connect issuer with automatic discovery, PKCE S256, and optional SIS ID claim matching for staff and students."),
            new ProviderPreset(
                    PROVIDER_CLASSLINK,
                    "ClassLink LaunchPad",
                    "OAuth 2.0 + PKCE",
                    "Sign in with ClassLink",
                    CLASSLINK_DEFAULT_ISSUER,
                    CLASSLINK_DEFAULT_AUTH,
                    CLASSLINK_DEFAULT_TOKEN,
                    CLASSLINK_DEFAULT_USERINFO,
                    CLASSLINK_DEFAULT_SCOPES,
                    CLASSLINK_DEFAULT_SIS_CLAIM,
                    "ClassLink OAuth 2.0 LaunchPad SSO with TenantId pinning and SourcedId / email resolution."),
            new ProviderPreset(
                    PROVIDER_CLEVER,
                    "Clever Instant Login",
                    "OAuth 2.0 + PKCE",
                    "Sign in with Clever",
                    CLEVER_DEFAULT_ISSUER,
                    CLEVER_DEFAULT_AUTH,
                    CLEVER_DEFAULT_TOKEN,
                    CLEVER_DEFAULT_USERINFO,
                    CLEVER_DEFAULT_SCOPES,
                    CLEVER_DEFAULT_SIS_CLAIM,
                    "Clever Instant Login v3.0 with district_id pinning, badge-friendly student sis_id lookup, and portal tile launch."),
            new ProviderPreset(
                    PROVIDER_GOOGLE,
                    "Google Workspace",
                    "OIDC 1.0 + PKCE",
                    "Sign in with Google",
                    "https://accounts.google.com",
                    "",
                    "",
                    "",
                    DEFAULT_OIDC_SCOPES,
                    "",
                    "Standard Google Workspace OpenID Connect sign-in with district email domain restrictions."),
            new ProviderPreset(
                    PROVIDER_ENTRA,
                    "Microsoft Entra ID",
                    "OIDC 1.0 + PKCE",
                    "Sign in with Microsoft",
                    "https://login.microsoftonline.com/<tenant-id>/v2.0",
                    "",
                    "",
                    "",
                    DEFAULT_OIDC_SCOPES,
                    "",
                    "Microsoft Entra ID v2.0 OpenID Connect sign-in with RFC 8176 MFA AMR verification."),
            new ProviderPreset(
                    PROVIDER_GENERIC,
                    "Generic OIDC",
                    "OIDC 1.0 + PKCE",
                    "District Single Sign-On",
                    "https://sso.example.org",
                    "",
                    "",
                    "",
                    DEFAULT_OIDC_SCOPES,
                    "",
                    "Any RFC-compliant OpenID Connect 1.0 provider supporting /.well-known/openid-configuration discovery."));

    private static final Map<String, ProviderPreset> PRESET_BY_KEY = buildPresetMap();

    private final DistrictOidcConfigRepository configs;
    private final AuthIdentityRepository identities;
    private final AuthSecrets secrets;
    private final SecureRandom random;
    private final HttpClient httpClient;

    @Autowired
    public K12SsoProviderService(
            DistrictOidcConfigRepository configs,
            AuthIdentityRepository identities,
            ObjectProvider<AuthSecrets> secretsProvider,
            Environment environment) {
        this(configs, identities, resolveSecrets(secretsProvider, environment));
    }

    public K12SsoProviderService(
            DistrictOidcConfigRepository configs,
            AuthIdentityRepository identities,
            AuthSecrets secrets) {
        this(configs, identities, secrets, new SecureRandom(), defaultHttpClient());
    }

    K12SsoProviderService(
            DistrictOidcConfigRepository configs,
            AuthIdentityRepository identities,
            AuthSecrets secrets,
            SecureRandom random,
            HttpClient httpClient) {
        this.configs = Objects.requireNonNull(configs, "configs");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.random = Objects.requireNonNull(random, "random");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
    }

    // ---- 1. Presets & Permissions ----------------------------------------------------------------------

    public List<ProviderPreset> presets() {
        return PRESETS;
    }

    /**
     * Returns {@code true} when {@code userId} holds active {@code security.sso_providers_manage},
     * {@code district.settings}, or {@code roles.edit}.
     */
    public boolean hasManagePermission(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return false;
        }
        try {
            Long count = JdbcClient.create(ds).sql("""
                            SELECT COUNT(*)
                            FROM dbo.user_role_assignments ura
                            JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                            JOIN dbo.users u ON u.id = ura.user_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND u.status = N'active'
                              AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                                  N'security.sso_providers_manage',
                                  N'district.settings',
                                  N'roles.edit'
                              )
                            """)
                    .param(userId)
                    .query(Long.class)
                    .single();
            return count != null && count > 0;
        } catch (DataAccessException ex) {
            log.debug("SSO permission lookup failed for user {}: {}", userId, ex.getMessage());
            return false;
        }
    }

    // ---- 2. District Admin CRUD & Connection Test ------------------------------------------------------

    public List<ProviderAdminView> listProviders(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return configs.listAllWithMetadata(ds).stream()
                .map(K12SsoProviderService::toAdminView)
                .toList();
    }

    public Optional<ProviderAdminView> findProvider(DataSource ds, long providerId) {
        Objects.requireNonNull(ds, "ds");
        if (providerId <= 0) {
            return Optional.empty();
        }
        return configs.findWithMetadataById(ds, providerId).map(K12SsoProviderService::toAdminView);
    }

    public ProviderAdminView saveProvider(
            DataSource ds, String districtSlug, long actorUserId, SaveProviderRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (districtSlug == null || districtSlug.isBlank()) {
            throw new IllegalArgumentException("District slug is required.");
        }
        requireManagePermission(ds, actorUserId);

        String provider = normalizeProvider(req.provider());
        ProviderPreset preset = PRESET_BY_KEY.get(provider);

        String displayName = trimToNull(req.displayName());
        if (displayName == null) {
            displayName = preset != null ? preset.defaultDisplayName() : "District Single Sign-On";
        }
        if (displayName.length() > 100) {
            throw new IllegalArgumentException("Display name must be 100 characters or fewer.");
        }

        String issuerUri = trimToNull(req.issuerUri());
        String authorizationUri = trimToNull(req.authorizationUri());
        String tokenUri = trimToNull(req.tokenUri());
        String userinfoUri = trimToNull(req.userinfoUri());
        String scopes = trimToNull(req.scopes());
        String sisIdClaim = trimToNull(req.sisIdClaim());

        switch (provider) {
            case PROVIDER_CLASSLINK -> {
                if (issuerUri == null) {
                    issuerUri = CLASSLINK_DEFAULT_ISSUER;
                }
                if (authorizationUri == null) {
                    authorizationUri = CLASSLINK_DEFAULT_AUTH;
                }
                if (tokenUri == null) {
                    tokenUri = CLASSLINK_DEFAULT_TOKEN;
                }
                if (userinfoUri == null) {
                    userinfoUri = CLASSLINK_DEFAULT_USERINFO;
                }
                if (scopes == null) {
                    scopes = CLASSLINK_DEFAULT_SCOPES;
                }
                if (sisIdClaim == null) {
                    sisIdClaim = CLASSLINK_DEFAULT_SIS_CLAIM;
                }
            }
            case PROVIDER_CLEVER -> {
                if (issuerUri == null) {
                    issuerUri = CLEVER_DEFAULT_ISSUER;
                }
                if (authorizationUri == null) {
                    authorizationUri = CLEVER_DEFAULT_AUTH;
                }
                if (tokenUri == null) {
                    tokenUri = CLEVER_DEFAULT_TOKEN;
                }
                if (userinfoUri == null) {
                    userinfoUri = CLEVER_DEFAULT_USERINFO;
                }
                if (scopes == null) {
                    scopes = CLEVER_DEFAULT_SCOPES;
                }
                if (sisIdClaim == null) {
                    sisIdClaim = CLEVER_DEFAULT_SIS_CLAIM;
                }
            }
            case PROVIDER_RAPIDIDENTITY -> {
                if (issuerUri == null) {
                    throw new IllegalArgumentException("RapidIdentity requires your district OIDC Issuer URL.");
                }
                if (scopes == null) {
                    scopes = RAPIDIDENTITY_DEFAULT_SCOPES;
                }
                if (sisIdClaim == null) {
                    sisIdClaim = RAPIDIDENTITY_DEFAULT_SIS_CLAIM;
                }
            }
            case PROVIDER_GOOGLE -> {
                if (issuerUri == null) {
                    issuerUri = "https://accounts.google.com";
                }
                if (scopes == null) {
                    scopes = DEFAULT_OIDC_SCOPES;
                }
            }
            default -> {
                if (issuerUri == null) {
                    throw new IllegalArgumentException("Issuer URL is required.");
                }
                if (scopes == null) {
                    scopes = DEFAULT_OIDC_SCOPES;
                }
            }
        }

        issuerUri = validateUrl(issuerUri, "Issuer URL", 400);
        if (authorizationUri != null) {
            authorizationUri = validateUrl(authorizationUri, "Authorization URL", 500);
        }
        if (tokenUri != null) {
            tokenUri = validateUrl(tokenUri, "Token URL", 500);
        }
        if (userinfoUri != null) {
            userinfoUri = validateUrl(userinfoUri, "Userinfo URL", 500);
        }

        String clientId = trimToNull(req.clientId());
        if (clientId == null) {
            throw new IllegalArgumentException("Client ID is required.");
        }
        if (clientId.length() > 255) {
            throw new IllegalArgumentException("Client ID must be 255 characters or fewer.");
        }
        if (scopes.length() > 400) {
            throw new IllegalArgumentException("Scopes must be 400 characters or fewer.");
        }

        String allowedEmailDomains = normalizeDomainList(req.allowedEmailDomains());
        if (allowedEmailDomains != null && allowedEmailDomains.length() > 1000) {
            throw new IllegalArgumentException("Allowed email domains must be 1000 characters or fewer.");
        }
        String externalDistrictId = trimToNull(req.externalDistrictId());
        if (externalDistrictId != null && externalDistrictId.length() > 120) {
            throw new IllegalArgumentException("External District / Tenant ID must be 120 characters or fewer.");
        }
        if (sisIdClaim != null && sisIdClaim.length() > 100) {
            throw new IllegalArgumentException("SIS ID claim name must be 100 characters or fewer.");
        }

        StoredProviderRow existing = null;
        if (req.id() != null && req.id() > 0) {
            existing = configs.findWithMetadataById(ds, req.id())
                    .orElseThrow(() -> new IllegalArgumentException("Identity provider not found."));
        }

        byte[] sealedSecret = resolveSealedSecret(
                districtSlug.trim(),
                issuerUri,
                clientId,
                req.clientSecret(),
                req.clearSecret(),
                existing);

        ProviderWrite write = new ProviderWrite(
                provider,
                displayName,
                issuerUri,
                clientId,
                sealedSecret,
                scopes,
                req.requireMfaAmr(),
                allowedEmailDomains,
                externalDistrictId,
                authorizationUri,
                tokenUri,
                userinfoUri,
                sisIdClaim,
                req.allowStudentPortalSso(),
                req.enabled());

        long savedId;
        try {
            if (existing == null) {
                savedId = configs.insert(ds, actorUserId, write);
            } else {
                configs.update(ds, actorUserId, existing.config().id(), write);
                savedId = existing.config().id();
            }
        } catch (DuplicateKeyException dup) {
            throw new IllegalArgumentException(
                    "An identity provider with that Issuer URL and Client ID already exists.", dup);
        }

        return configs.findWithMetadataById(ds, savedId)
                .map(K12SsoProviderService::toAdminView)
                .orElseThrow(() -> new IllegalStateException("Saved identity provider could not be reloaded."));
    }

    public void toggleProvider(DataSource ds, long actorUserId, long providerId, boolean enabled) {
        Objects.requireNonNull(ds, "ds");
        requireManagePermission(ds, actorUserId);
        if (!configs.setEnabled(ds, actorUserId, providerId, enabled)) {
            throw new IllegalArgumentException("Identity provider not found.");
        }
    }

    public void deleteProvider(DataSource ds, long actorUserId, long providerId) {
        Objects.requireNonNull(ds, "ds");
        requireManagePermission(ds, actorUserId);
        if (!configs.delete(ds, actorUserId, providerId)) {
            throw new IllegalArgumentException("Identity provider not found.");
        }
    }

    public ConnectionTestResult testProvider(DataSource ds, long providerId) {
        Objects.requireNonNull(ds, "ds");
        StoredProviderRow row = configs.findWithMetadataById(ds, providerId)
                .orElseThrow(() -> new IllegalArgumentException("Identity provider not found."));
        DistrictOidcConfig cfg = row.config();

        if (cfg.isOAuth2PortalFlow()) {
            return testOAuth2PortalProvider(cfg);
        }
        return testOidcDiscoveryProvider(cfg);
    }

    private ConnectionTestResult testOAuth2PortalProvider(DistrictOidcConfig cfg) {
        String authUri = effectiveAuthUri(cfg);
        String tokenUri = effectiveTokenUri(cfg);
        String userinfoUri = effectiveUserinfoUri(cfg);
        List<String> issues = new ArrayList<>();
        try {
            validateUrl(authUri, "Authorization URL", 500);
        } catch (IllegalArgumentException e) {
            issues.add(e.getMessage());
        }
        try {
            validateUrl(tokenUri, "Token URL", 500);
        } catch (IllegalArgumentException e) {
            issues.add(e.getMessage());
        }
        try {
            validateUrl(userinfoUri, "Userinfo URL", 500);
        } catch (IllegalArgumentException e) {
            issues.add(e.getMessage());
        }
        if (cfg.clientId() == null || cfg.clientId().isBlank()) {
            issues.add("Client ID is missing.");
        }
        if (cfg.clientSecretCiphertext() == null || cfg.clientSecretCiphertext().length == 0) {
            issues.add("Client secret is not configured.");
        }
        if (!issues.isEmpty()) {
            return new ConnectionTestResult(false, String.join(" ", issues), authUri, tokenUri);
        }
        String label = providerLabel(cfg.provider());
        String pinNote = (cfg.externalDistrictId() != null && !cfg.externalDistrictId().isBlank())
                ? " Tenant pin: " + cfg.externalDistrictId() + "."
                : " Consider pinning External District / Tenant ID for stricter isolation.";
        return new ConnectionTestResult(
                true,
                label + " OAuth 2.0 endpoints, Client ID, and sealed client secret are configured." + pinNote,
                authUri,
                tokenUri);
    }

    private ConnectionTestResult testOidcDiscoveryProvider(DistrictOidcConfig cfg) {
        String base = cfg.issuerUri().endsWith("/")
                ? cfg.issuerUri().substring(0, cfg.issuerUri().length() - 1)
                : cfg.issuerUri();
        String discoveryUrl = base + "/.well-known/openid-configuration";
        try {
            validateUrl(discoveryUrl, "OIDC discovery URL", 600);
            HttpRequest req = HttpRequest.newBuilder(URI.create(discoveryUrl))
                    .timeout(READ_TIMEOUT)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                return new ConnectionTestResult(
                        false,
                        "OIDC discovery returned HTTP " + resp.statusCode() + " from " + discoveryUrl,
                        null,
                        null);
            }
            JsonNode root = JSON.readTree(resp.body());
            String authEndpoint = jsonText(root, "authorization_endpoint");
            String tokenEndpoint = jsonText(root, "token_endpoint");
            String discoveredIssuer = jsonText(root, "issuer");
            if (authEndpoint == null || tokenEndpoint == null) {
                return new ConnectionTestResult(
                        false,
                        "OIDC discovery document did not include authorization_endpoint and token_endpoint.",
                        authEndpoint,
                        tokenEndpoint);
            }
            return new ConnectionTestResult(
                    true,
                    "OIDC discovery succeeded for " + (discoveredIssuer != null ? discoveredIssuer : cfg.issuerUri()) + ".",
                    authEndpoint,
                    tokenEndpoint);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new ConnectionTestResult(false, "OIDC discovery request was interrupted.", null, null);
        } catch (IOException | RuntimeException ex) {
            return new ConnectionTestResult(
                    false,
                    "OIDC discovery failed: " + (ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()),
                    null,
                    null);
        }
    }

    // ---- 3. K-12 OAuth2 Portal Authorization & Callback Engine (Clever & ClassLink) --------------------

    public K12AuthStart beginK12OAuth2(DistrictOidcConfig config, String redirectUri) {
        Objects.requireNonNull(config, "config");
        if (!config.isOAuth2PortalFlow()) {
            throw new IllegalArgumentException("Provider " + config.provider() + " does not use K-12 OAuth2 portal flow.");
        }
        if (redirectUri == null || redirectUri.isBlank()) {
            throw new IllegalArgumentException("redirectUri is required.");
        }

        String state = randomBase64Url(32);
        String codeVerifier = randomBase64Url(32);
        String codeChallenge = pkceS256(codeVerifier);

        String authUri = effectiveAuthUri(config);
        Map<String, String> params = new LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", config.clientId());
        params.put("redirect_uri", redirectUri);
        params.put("state", state);
        params.put("code_challenge", codeChallenge);
        params.put("code_challenge_method", "S256");

        String scopeParam = String.join(" ", config.scopes()).trim();
        if (!scopeParam.isEmpty()) {
            params.put("scope", scopeParam);
        }
        if (PROVIDER_CLEVER.equalsIgnoreCase(config.provider())
                && config.externalDistrictId() != null
                && !config.externalDistrictId().isBlank()) {
            params.put("district_id", config.externalDistrictId().trim());
        }

        StringBuilder url = new StringBuilder(authUri);
        url.append(authUri.contains("?") ? '&' : '?');
        boolean first = true;
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!first) {
                url.append('&');
            }
            first = false;
            url.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
        }
        return new K12AuthStart(url.toString(), state, codeVerifier);
    }

    public K12VerifiedIdentity completeK12OAuth2(
            DataSource ds,
            String districtSlug,
            DistrictOidcConfig config,
            String code,
            String redirectUri,
            String codeVerifier) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(config, "config");
        if (!config.isOAuth2PortalFlow()) {
            throw new IllegalArgumentException("Provider " + config.provider() + " does not use K-12 OAuth2 portal flow.");
        }
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("Authorization code is missing.");
        }
        if (redirectUri == null || redirectUri.isBlank()) {
            throw new IllegalArgumentException("redirectUri is missing.");
        }

        String clientSecret = decryptClientSecret(districtSlug, config);
        String accessToken = exchangeAuthorizationCode(config, code.trim(), redirectUri, codeVerifier, clientSecret);

        if (PROVIDER_CLEVER.equalsIgnoreCase(config.provider())) {
            return resolveCleverIdentity(config, accessToken);
        }
        if (PROVIDER_CLASSLINK.equalsIgnoreCase(config.provider())) {
            return resolveClassLinkIdentity(config, accessToken);
        }
        throw new IllegalArgumentException("Unsupported K-12 OAuth2 provider: " + config.provider());
    }

    /**
     * Resolves an active SIS {@link DirectoryUser} from a verified Clever or ClassLink identity:
     * matches by linked {@code (issuer, subject)} first, then verified email honoring
     * {@code allowedEmailDomains}, then {@code sis_id} via {@link AuthIdentityRepository#findActiveUserBySisId},
     * linking {@code (issuer, subject)} on first match.
     */
    public Optional<DirectoryUser> resolveUserFromIdentity(
            DataSource ds, DistrictOidcConfig config, K12VerifiedIdentity id) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(config, "config");
        if (id == null || isBlank(id.issuer()) || isBlank(id.subject())) {
            return Optional.empty();
        }
        boolean hasEmail = !isBlank(id.email());
        if (hasEmail && !OidcSignInPolicy.emailDomainAllowed(config, id.email())) {
            return Optional.empty();
        }

        Optional<DirectoryUser> user = identities.findActiveUserByOidcSubject(ds, id.issuer(), id.subject());
        if (user.isEmpty() && hasEmail && OidcSignInPolicy.emailDomainAllowed(config, id.email())) {
            Optional<DirectoryUser> byEmail = identities.findActiveUserByEmail(ds, id.email());
            if (byEmail.isPresent()) {
                identities.linkOidcSubject(ds, byEmail.get().id(), id.issuer(), id.subject(), id.email().trim());
                user = identities.findActiveUserByOidcSubject(ds, id.issuer(), id.subject());
            }
        }
        if (user.isEmpty() && !isBlank(id.sisId())) {
            Optional<DirectoryUser> bySisId = identities.findActiveUserBySisId(ds, id.sisId());
            if (bySisId.isPresent()) {
                String linkEmail = hasEmail ? id.email().trim() : bySisId.get().email();
                identities.linkOidcSubject(ds, bySisId.get().id(), id.issuer(), id.subject(), linkEmail);
                user = identities.findActiveUserByOidcSubject(ds, id.issuer(), id.subject());
            }
        }
        if (user.isPresent()
                && !config.allowStudentPortalSso()
                && identities.isStudentPortalOnlyUser(ds, user.get().id())) {
            return Optional.empty();
        }
        return user;
    }

    // ---- Token & UserInfo Exchange Helpers -------------------------------------------------------------

    private String exchangeAuthorizationCode(
            DistrictOidcConfig config,
            String code,
            String redirectUri,
            String codeVerifier,
            String clientSecret) {
        String tokenUri = effectiveTokenUri(config);
        validateUrl(tokenUri, "Token URL", 500);

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(tokenUri))
                .timeout(READ_TIMEOUT)
                .header("Accept", "application/json");

        if (PROVIDER_CLEVER.equalsIgnoreCase(config.provider())) {
            ObjectNode payload = JSON.createObjectNode();
            payload.put("code", code);
            payload.put("grant_type", "authorization_code");
            payload.put("redirect_uri", redirectUri);
            if (!isBlank(codeVerifier)) {
                payload.put("code_verifier", codeVerifier);
            }
            if (clientSecret != null) {
                String basic = Base64.getEncoder().encodeToString(
                        (config.clientId() + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
                reqBuilder.header("Authorization", "Basic " + basic);
            } else {
                payload.put("client_id", config.clientId());
            }
            reqBuilder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload), StandardCharsets.UTF_8));
        } else {
            Map<String, String> form = new LinkedHashMap<>();
            form.put("grant_type", "authorization_code");
            form.put("code", code);
            form.put("redirect_uri", redirectUri);
            form.put("client_id", config.clientId());
            if (clientSecret != null) {
                form.put("client_secret", clientSecret);
            }
            if (!isBlank(codeVerifier)) {
                form.put("code_verifier", codeVerifier);
            }
            reqBuilder.header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form), StandardCharsets.UTF_8));
        }

        JsonNode tokenJson = sendJsonRequest(reqBuilder.build(), "Token exchange");
        String accessToken = jsonText(tokenJson, "access_token");
        if (accessToken == null) {
            throw new IllegalStateException("Token endpoint response did not contain access_token.");
        }
        return accessToken;
    }

    private K12VerifiedIdentity resolveCleverIdentity(DistrictOidcConfig config, String accessToken) {
        String meUri = effectiveUserinfoUri(config);
        validateUrl(meUri, "Clever userinfo URL", 500);

        JsonNode meRoot = getBearerJson(meUri, accessToken, "Clever /v3.0/me");
        JsonNode meData = meRoot.path("data");
        String cleverUserId = jsonText(meData, "id");
        String cleverDistrict = jsonText(meData, "district");
        if (cleverUserId == null) {
            throw new IllegalStateException("Clever /v3.0/me response did not include data.id.");
        }
        if (!isBlank(config.externalDistrictId()) && !config.externalDistrictId().trim().equals(cleverDistrict)) {
            throw new SecurityException("Clever district_id mismatch.");
        }

        String userUri = deriveCleverUserUri(meUri, cleverUserId);
        validateUrl(userUri, "Clever user URL", 600);
        JsonNode userRoot = getBearerJson(userUri, accessToken, "Clever /v3.0/users");
        JsonNode userData = userRoot.path("data");

        String email = jsonText(userData, "email");
        JsonNode roles = userData.path("roles");
        String claimName = !isBlank(config.sisIdClaim()) ? config.sisIdClaim().trim() : CLEVER_DEFAULT_SIS_CLAIM;
        String sisId = firstNonBlank(
                jsonText(roles.path("student"), claimName),
                jsonText(roles.path("teacher"), claimName),
                jsonText(roles.path("staff"), claimName),
                jsonText(roles.path("district_admin"), claimName),
                jsonText(roles.path("school_admin"), claimName),
                jsonText(roles.path("student"), "sis_id"),
                jsonText(roles.path("teacher"), "sis_id"),
                jsonText(roles.path("staff"), "staff_id"),
                jsonText(userData, claimName),
                jsonText(userData, "sis_id"));

        JsonNode nameNode = userData.path("name");
        String displayName = joinName(jsonText(nameNode, "first"), jsonText(nameNode, "last"));

        return new K12VerifiedIdentity(
                PROVIDER_CLEVER,
                config.issuerUri(),
                cleverUserId,
                email,
                sisId,
                displayName,
                cleverDistrict);
    }

    private K12VerifiedIdentity resolveClassLinkIdentity(DistrictOidcConfig config, String accessToken) {
        String infoUri = effectiveUserinfoUri(config);
        validateUrl(infoUri, "ClassLink userinfo URL", 500);

        JsonNode root = getBearerJson(infoUri, accessToken, "ClassLink /v2/my/info");
        String tenantId = firstNonBlank(jsonText(root, "TenantId"), jsonText(root, "tenantId"), jsonText(root, "Tenant"));
        if (!isBlank(config.externalDistrictId()) && !config.externalDistrictId().trim().equals(tenantId)) {
            throw new SecurityException("ClassLink TenantId mismatch.");
        }

        String claimName = !isBlank(config.sisIdClaim()) ? config.sisIdClaim().trim() : CLASSLINK_DEFAULT_SIS_CLAIM;
        String sisId = firstNonBlank(
                jsonText(root, claimName),
                jsonText(root, "SourcedId"),
                jsonText(root, "SisId"),
                jsonText(root, "sis_id"));
        String subject = firstNonBlank(
                jsonText(root, "UserId"),
                jsonText(root, "SourcedId"),
                jsonText(root, "LoginId"),
                jsonText(root, "sub"));
        if (subject == null) {
            throw new IllegalStateException("ClassLink /v2/my/info response did not include UserId or SourcedId.");
        }
        String email = firstNonBlank(jsonText(root, "Email"), jsonText(root, "email"));
        String displayName = firstNonBlank(
                jsonText(root, "DisplayName"),
                joinName(jsonText(root, "FirstName"), jsonText(root, "LastName")));

        return new K12VerifiedIdentity(
                PROVIDER_CLASSLINK,
                config.issuerUri(),
                subject,
                email,
                sisId,
                displayName,
                tenantId);
    }

    private JsonNode getBearerJson(String uri, String accessToken, String label) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(uri))
                .timeout(READ_TIMEOUT)
                .header("Authorization", "Bearer " + accessToken)
                .header("Accept", "application/json")
                .GET()
                .build();
        return sendJsonRequest(req, label);
    }

    private JsonNode sendJsonRequest(HttpRequest request, String label) {
        try {
            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException(label + " failed with HTTP " + response.statusCode());
            }
            return JSON.readTree(response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(label + " was interrupted", ex);
        } catch (IOException ex) {
            throw new IllegalStateException(label + " I/O failure: " + ex.getMessage(), ex);
        }
    }

    static String deriveCleverUserUri(String userinfoUri, String userId) {
        String trimmed = userinfoUri.endsWith("/")
                ? userinfoUri.substring(0, userinfoUri.length() - 1)
                : userinfoUri;
        String base;
        if (trimmed.endsWith("/v3.0/me")) {
            base = trimmed.substring(0, trimmed.length() - "/v3.0/me".length());
        } else if (trimmed.endsWith("/me")) {
            base = trimmed.substring(0, trimmed.length() - "/me".length());
        } else {
            URI uri = URI.create(trimmed);
            base = uri.getScheme() + "://" + uri.getAuthority();
        }
        return base + "/v3.0/users/" + urlEncode(userId);
    }

    // ---- Private Helpers -------------------------------------------------------------------------------

    private void requireManagePermission(DataSource ds, long actorUserId) {
        if (actorUserId <= 0 || !hasManagePermission(ds, actorUserId)) {
            throw new SecurityException("Missing required permission: " + K12SsoModels.PERM_SSO_PROVIDERS_MANAGE);
        }
    }

    private byte[] resolveSealedSecret(
            String districtSlug,
            String issuerUri,
            String clientId,
            String rawSecret,
            boolean clearSecret,
            StoredProviderRow existing) {
        if (clearSecret) {
            return null;
        }
        if (rawSecret != null && !rawSecret.isBlank()) {
            String trimmed = rawSecret.trim();
            if (trimmed.length() > 512) {
                throw new IllegalArgumentException("Client secret must be 512 characters or fewer.");
            }
            return secrets.encrypt(
                    trimmed.getBytes(StandardCharsets.UTF_8),
                    AuthSecrets.oidcClientSecretContext(districtSlug, issuerUri, clientId));
        }
        if (existing != null && existing.config().clientSecretCiphertext() != null) {
            boolean contextChanged = !existing.config().issuerUri().equals(issuerUri)
                    || !existing.config().clientId().equals(clientId);
            if (contextChanged) {
                throw new IllegalArgumentException(
                        "Re-enter the client secret (or check Clear secret) when changing the Issuer URL or Client ID.");
            }
            return existing.config().clientSecretCiphertext();
        }
        return null;
    }

    private String decryptClientSecret(String districtSlug, DistrictOidcConfig config) {
        if (config.clientSecretCiphertext() == null || config.clientSecretCiphertext().length == 0) {
            return null;
        }
        byte[] raw = secrets.decrypt(
                config.clientSecretCiphertext(),
                AuthSecrets.oidcClientSecretContext(districtSlug, config.issuerUri(), config.clientId()));
        return new String(raw, StandardCharsets.UTF_8);
    }

    private String randomBase64Url(int byteCount) {
        byte[] buf = new byte[byteCount];
        random.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    private static String pkceS256(String codeVerifier) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha256.digest(codeVerifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String effectiveAuthUri(DistrictOidcConfig cfg) {
        if (!isBlank(cfg.authorizationUri())) {
            return cfg.authorizationUri().trim();
        }
        if (PROVIDER_CLEVER.equalsIgnoreCase(cfg.provider())) {
            return CLEVER_DEFAULT_AUTH;
        }
        if (PROVIDER_CLASSLINK.equalsIgnoreCase(cfg.provider())) {
            return CLASSLINK_DEFAULT_AUTH;
        }
        return cfg.issuerUri();
    }

    private static String effectiveTokenUri(DistrictOidcConfig cfg) {
        if (!isBlank(cfg.tokenUri())) {
            return cfg.tokenUri().trim();
        }
        if (PROVIDER_CLEVER.equalsIgnoreCase(cfg.provider())) {
            return CLEVER_DEFAULT_TOKEN;
        }
        if (PROVIDER_CLASSLINK.equalsIgnoreCase(cfg.provider())) {
            return CLASSLINK_DEFAULT_TOKEN;
        }
        return cfg.issuerUri();
    }

    private static String effectiveUserinfoUri(DistrictOidcConfig cfg) {
        if (!isBlank(cfg.userinfoUri())) {
            return cfg.userinfoUri().trim();
        }
        if (PROVIDER_CLEVER.equalsIgnoreCase(cfg.provider())) {
            return CLEVER_DEFAULT_USERINFO;
        }
        if (PROVIDER_CLASSLINK.equalsIgnoreCase(cfg.provider())) {
            return CLASSLINK_DEFAULT_USERINFO;
        }
        return cfg.issuerUri();
    }

    private static String normalizeProvider(String raw) {
        String p = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_PROVIDERS.contains(p)) {
            throw new IllegalArgumentException("Unsupported identity provider type: " + raw);
        }
        return p;
    }

    static String validateUrl(String raw, String fieldName, int maxLength) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(fieldName + " is required.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(fieldName + " must be " + maxLength + " characters or fewer.");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(fieldName + " is not a valid URL.", ex);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isBlank() || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(fieldName + " must include a valid host with no embedded credentials.");
        }
        boolean isLoopback = "127.0.0.1".equals(host) || "localhost".equals(host);
        if (!"https".equals(scheme) && !("http".equals(scheme) && isLoopback)) {
            throw new IllegalArgumentException(fieldName + " must use https://.");
        }
        return trimmed;
    }

    private static String normalizeDomainList(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        List<String> domains = new ArrayList<>();
        for (String token : raw.split("[,\\s]+")) {
            String cleaned = token.trim().toLowerCase(Locale.ROOT);
            if (cleaned.startsWith("@")) {
                cleaned = cleaned.substring(1);
            }
            if (!cleaned.isEmpty() && !domains.contains(cleaned)) {
                domains.add(cleaned);
            }
        }
        return domains.isEmpty() ? null : String.join(",", domains);
    }

    private static ProviderAdminView toAdminView(StoredProviderRow row) {
        DistrictOidcConfig cfg = row.config();
        String callbackPath = cfg.isOAuth2PortalFlow()
                ? "/auth/k12/" + cfg.id() + "/callback"
                : "/login/oauth2/code/" + cfg.registrationId();
        return new ProviderAdminView(
                cfg.id(),
                cfg.provider(),
                providerLabel(cfg.provider()),
                protocolLabel(cfg.provider()),
                cfg.displayName(),
                cfg.issuerUri(),
                cfg.clientId(),
                cfg.clientSecretCiphertext() != null && cfg.clientSecretCiphertext().length > 0,
                String.join(" ", cfg.scopes()),
                cfg.requireMfaAmr(),
                String.join(", ", cfg.allowedEmailDomains()),
                cfg.externalDistrictId(),
                cfg.authorizationUri(),
                cfg.tokenUri(),
                cfg.userinfoUri(),
                cfg.sisIdClaim(),
                cfg.allowStudentPortalSso(),
                row.enabled(),
                callbackPath,
                cfg.signInPath(),
                row.updatedAt());
    }

    private static String providerLabel(String provider) {
        ProviderPreset preset = provider == null ? null : PRESET_BY_KEY.get(provider.toLowerCase(Locale.ROOT));
        if (preset != null) {
            return preset.label();
        }
        if (PROVIDER_WORKOS.equalsIgnoreCase(provider)) {
            return "WorkOS";
        }
        return provider == null ? "OIDC" : provider;
    }

    private static String protocolLabel(String provider) {
        ProviderPreset preset = provider == null ? null : PRESET_BY_KEY.get(provider.toLowerCase(Locale.ROOT));
        return preset != null ? preset.protocolLabel() : "OIDC 1.0 + PKCE";
    }

    private static Map<String, ProviderPreset> buildPresetMap() {
        Map<String, ProviderPreset> map = new LinkedHashMap<>();
        for (ProviderPreset p : PRESETS) {
            map.put(p.providerKey(), p);
        }
        return Map.copyOf(map);
    }

    private static AuthSecrets resolveSecrets(ObjectProvider<AuthSecrets> provider, Environment environment) {
        AuthSecrets bean = provider != null ? provider.getIfAvailable() : null;
        if (bean != null) {
            return bean;
        }
        String prop = environment != null ? environment.getProperty("hydrogen.auth.secret-key") : null;
        if (prop != null && !prop.isBlank()) {
            return AuthSecrets.fromBase64(prop);
        }
        byte[] ephemeral = new byte[AuthSecrets.KEY_BYTES];
        new SecureRandom().nextBytes(ephemeral);
        return new AuthSecrets(ephemeral);
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private static String encodeForm(Map<String, String> form) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(urlEncode(e.getKey())).append('=').append(urlEncode(e.getValue()));
        }
        return sb.toString();
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String jsonText(JsonNode parent, String field) {
        if (parent == null || field == null || field.isBlank()) {
            return null;
        }
        JsonNode node = parent.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        String val;
        if (node.isString()) {
            val = node.asString();
        } else if (node.isNumber() || node.isBoolean()) {
            val = node.toString();
        } else {
            return null;
        }
        String trimmed = val == null ? "" : val.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private static String joinName(String first, String last) {
        String f = trimToNull(first);
        String l = trimToNull(last);
        if (f != null && l != null) {
            return f + " " + l;
        }
        return f != null ? f : l;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
