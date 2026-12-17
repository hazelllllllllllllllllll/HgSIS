package org.hydrogen.web.security;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.DistrictOidcConfig;
import org.hydrogen.domain.auth.DistrictOidcConfigRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.oidc.IdTokenClaimNames;

/**
 * Spring Security's OIDC client registrations, read from the current district's own
 * {@code dbo.district_oidc_configs} instead of application properties.
 *
 * <p>A registration id is {@code oidc-<row id>} and is looked up in the district bound to the request, so the same
 * id on two districts' hosts means each district's own provider, and one district's id can never start a sign-in
 * with another's client. The provider's endpoints come from its OIDC discovery document ({@code issuer_uri} plus
 * {@code /.well-known/openid-configuration}), which works for Entra ID, Google, WorkOS and any standard issuer. A
 * client with a secret authenticates with HTTP Basic; one without is a public client and uses PKCE.
 *
 * <p>Discovered registrations are cached per district for {@code ttl}. The cache key includes everything taken from
 * the row, so an edited row is picked up on its next use.
 */
public final class TenantClientRegistrationRepository implements ClientRegistrationRepository {

    private static final Logger log = LoggerFactory.getLogger(TenantClientRegistrationRepository.class);
    private static final String PREFIX = "oidc-";

    private record CacheKey(String districtSlug, long id, String issuer, String clientId, int secretHash, List<String> scopes,
            String displayName) {}

    private record Cached(ClientRegistration registration, Instant fetchedAt) {}

    private final TenantPoolManager pools;
    private final DistrictOidcConfigRepository configs;
    private final AuthSecrets secrets;
    private final Duration ttl;
    private final Clock clock;
    private final Map<CacheKey, Cached> cache = new ConcurrentHashMap<>();

    public TenantClientRegistrationRepository(TenantPoolManager pools, DistrictOidcConfigRepository configs,
            AuthSecrets secrets, Duration ttl, Clock clock) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.configs = Objects.requireNonNull(configs, "configs");
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The current district's enabled providers, for the sign-in page. Empty when no district is bound. */
    public List<DistrictOidcConfig> currentDistrictProviders() {
        return TenantContext.current().map(t -> configs.listEnabled(dataSource(t))).orElse(List.of());
    }

    /** The current district's provider row behind a registration id. */
    public Optional<DistrictOidcConfig> currentDistrictConfig(String registrationId) {
        Optional<TenantDescriptor> tenant = TenantContext.current();
        Long id = idOf(registrationId);
        if (tenant.isEmpty() || id == null) {
            return Optional.empty();
        }
        return configs.findEnabled(dataSource(tenant.get()), id);
    }

    @Override
    public ClientRegistration findByRegistrationId(String registrationId) {
        Optional<TenantDescriptor> tenant = TenantContext.current();
        Optional<DistrictOidcConfig> config = currentDistrictConfig(registrationId);
        if (tenant.isEmpty() || config.isEmpty()) {
            return null;
        }
        DistrictOidcConfig row = config.get();
        if (row.isOAuth2PortalFlow()) {
            return null;
        }
        CacheKey key = new CacheKey(tenant.get().slug(), row.id(), row.issuerUri(), row.clientId(),
                Arrays.hashCode(row.clientSecretCiphertext()), row.scopes(), row.displayName());
        Cached cached = cache.get(key);
        Instant now = clock.instant();
        if (cached != null && now.isBefore(cached.fetchedAt().plus(ttl))) {
            return cached.registration();
        }
        cache.keySet().removeIf(k -> k.districtSlug().equals(key.districtSlug()) && k.id() == key.id());
        try {
            ClientRegistration registration = build(tenant.get().slug(), row);
            cache.put(key, new Cached(registration, now));
            return registration;
        } catch (RuntimeException e) {
            log.warn("OIDC provider {} of district {} could not be loaded from {}: {}",
                    row.registrationId(), tenant.get().slug(), row.issuerUri(), e.toString());
            return null;
        }
    }

    private ClientRegistration build(String districtSlug, DistrictOidcConfig row) {
        ClientRegistration.Builder builder = ClientRegistrations.fromIssuerLocation(row.issuerUri())
                .registrationId(row.registrationId())
                .clientName(row.displayName())
                .clientId(row.clientId())
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .userNameAttributeName(IdTokenClaimNames.SUB)
                .scope(row.scopes().isEmpty() ? List.of("openid", "profile", "email") : row.scopes());
        if (row.clientSecretCiphertext() == null) {
            builder.clientSecret(null).clientAuthenticationMethod(ClientAuthenticationMethod.NONE);
        } else {
            byte[] secret = secrets.decrypt(row.clientSecretCiphertext(),
                    AuthSecrets.oidcClientSecretContext(districtSlug, row.issuerUri(), row.clientId()));
            builder.clientSecret(new String(secret, StandardCharsets.UTF_8))
                    .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC);
        }
        return builder.build();
    }

    private DataSource dataSource(TenantDescriptor tenant) {
        return pools.primaryFor(tenant);
    }

    static Long idOf(String registrationId) {
        if (registrationId == null || !registrationId.startsWith(PREFIX) || registrationId.length() > PREFIX.length() + 18) {
            return null;
        }
        try {
            long id = Long.parseLong(registrationId.substring(PREFIX.length()));
            return id > 0 ? id : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
