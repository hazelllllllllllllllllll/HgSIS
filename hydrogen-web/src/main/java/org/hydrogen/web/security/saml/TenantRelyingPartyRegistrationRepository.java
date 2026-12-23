package org.hydrogen.web.security.saml;

import jakarta.servlet.http.HttpServletRequest;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.saml.SamlIdpConfigService;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpRuntimeConfig;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpView;
import org.hydrogen.domain.auth.saml.SamlSpKeystoreService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.saml2.core.Saml2X509Credential;
import org.springframework.security.saml2.provider.service.registration.RelyingPartyRegistration;
import org.springframework.security.saml2.provider.service.registration.RelyingPartyRegistrationRepository;
import org.springframework.security.saml2.provider.service.registration.Saml2MessageBinding;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Multi-tenant Spring Security {@link RelyingPartyRegistrationRepository} backed by each district's own
 * {@code dbo.saml_identity_providers} table ({@code V084}).
 *
 * <p>Every lookup resolves against the district currently bound in {@link TenantContext}, guaranteeing strict
 * tenant isolation: a registration id such as {@code saml-1} on one district's host can never resolve or leak
 * another district's SAML 2.0 provider or SP signing material.
 *
 * <p>Built registrations are cached per district with a composite key covering row metadata, SP key fingerprint,
 * IdP certificate hash, and {@code updatedAt}, bounded by {@code ttl} and explicitly evicted via
 * {@link #evictDistrict(String)} whenever an administrator saves, toggles, or rotates certificates.
 */
public final class TenantRelyingPartyRegistrationRepository implements RelyingPartyRegistrationRepository {

    private static final Logger log = LoggerFactory.getLogger(TenantRelyingPartyRegistrationRepository.class);

    private record CacheKey(
            String districtSlug,
            long id,
            String spEntityId,
            String spKeyFingerprintSha256,
            String idpEntityId,
            String idpSsoUrl,
            int idpCertHash,
            String nameIdFormat,
            Instant updatedAt) {}

    private record Cached(RelyingPartyRegistration registration, Instant fetchedAt) {}

    private final TenantPoolManager pools;
    private final SamlIdpConfigService samlConfigs;
    private final Duration ttl;
    private final Clock clock;
    private final Map<CacheKey, Cached> cache = new ConcurrentHashMap<>();

    public TenantRelyingPartyRegistrationRepository(
            TenantPoolManager pools,
            SamlIdpConfigService samlConfigs,
            Duration ttl,
            Clock clock) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.samlConfigs = samlConfigs;
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Returns the current district's enabled SAML 2.0 providers for {@code /sign-in}, or empty if unavailable. */
    public List<SamlIdpView> currentDistrictProviders() {
        if (samlConfigs == null) {
            return List.of();
        }
        return TenantContext.current()
                .map(tenant -> samlConfigs.listEnabledProviders(dataSource(tenant)))
                .orElse(List.of());
    }

    /** Looks up an enabled SAML 2.0 provider view for the current district by {@code registrationId} or slug. */
    public Optional<SamlIdpView> currentDistrictProvider(String registrationId) {
        if (samlConfigs == null || registrationId == null || registrationId.isBlank()) {
            return Optional.empty();
        }
        Optional<TenantDescriptor> tenant = TenantContext.current();
        if (tenant.isEmpty()) {
            return Optional.empty();
        }
        String publicBaseUrl = currentRequestPublicBaseUrl();
        return samlConfigs
                .loadRuntimeByRegistrationId(dataSource(tenant.get()), tenant.get().slug(), registrationId, publicBaseUrl)
                .map(SamlIdpRuntimeConfig::view);
    }

    /** Explicitly evicts all cached SAML 2.0 registrations for a district after admin mutations. */
    public void evictDistrict(String districtSlug) {
        if (districtSlug == null || districtSlug.isBlank()) {
            return;
        }
        String trimmed = districtSlug.trim();
        cache.keySet().removeIf(k -> k.districtSlug().equals(trimmed));
    }

    @Override
    public RelyingPartyRegistration findByRegistrationId(String registrationId) {
        if (samlConfigs == null || registrationId == null || registrationId.isBlank()) {
            return null;
        }
        Optional<TenantDescriptor> tenant = TenantContext.current();
        if (tenant.isEmpty()) {
            return null;
        }
        String districtSlug = tenant.get().slug();
        String publicBaseUrl = currentRequestPublicBaseUrl();
        Optional<SamlIdpRuntimeConfig> runtimeOpt;
        try {
            runtimeOpt = samlConfigs.loadRuntimeByRegistrationId(
                    dataSource(tenant.get()), districtSlug, registrationId, publicBaseUrl);
        } catch (RuntimeException ex) {
            log.warn("SAML provider {} of district {} could not be loaded: {}",
                    registrationId, districtSlug, ex.getMessage());
            return null;
        }
        if (runtimeOpt.isEmpty()) {
            return null;
        }
        SamlIdpRuntimeConfig runtime = runtimeOpt.get();
        SamlIdpView view = runtime.view();
        CacheKey key = new CacheKey(
                districtSlug,
                view.id(),
                view.spEntityId(),
                view.spKeyFingerprintSha256(),
                view.idpEntityId(),
                view.idpSsoUrl(),
                Objects.hashCode(view.idpX509CertPem()),
                view.nameIdFormat(),
                view.updatedAt());

        Instant now = clock.instant();
        Cached cached = cache.get(key);
        if (cached != null && now.isBefore(cached.fetchedAt().plus(ttl))) {
            return cached.registration();
        }

        cache.keySet().removeIf(k -> k.districtSlug().equals(districtSlug) && k.id() == view.id());
        try {
            RelyingPartyRegistration built = buildRegistration(runtime);
            cache.put(key, new Cached(built, now));
            return built;
        } catch (RuntimeException ex) {
            log.warn("SAML provider {} of district {} failed credential construction: {}",
                    view.registrationId(), districtSlug, ex.getMessage());
            return null;
        }
    }

    private RelyingPartyRegistration buildRegistration(SamlIdpRuntimeConfig runtime) {
        SamlIdpView view = runtime.view();
        X509Certificate idpCert = SamlSpKeystoreService.parseX509Certificate(view.idpX509CertPem());
        X509Certificate spCert = SamlSpKeystoreService.parseX509Certificate(view.spX509CertPem());
        PrivateKey spPrivateKey = SamlSpKeystoreService.parsePrivateKeyPem(runtime.spPrivateKeyPem());

        Saml2X509Credential spSigning = Saml2X509Credential.signing(spPrivateKey, spCert);
        Saml2X509Credential spDecryption = Saml2X509Credential.decryption(spPrivateKey, spCert);
        Saml2X509Credential idpVerification = Saml2X509Credential.verification(idpCert);

        RelyingPartyRegistration.Builder builder = RelyingPartyRegistration
                .withRegistrationId(view.registrationId())
                .entityId(view.spEntityId())
                .assertionConsumerServiceLocation("{baseUrl}/login/saml2/sso/{registrationId}")
                .assertionConsumerServiceBinding(Saml2MessageBinding.POST)
                .signingX509Credentials(c -> c.add(spSigning))
                .decryptionX509Credentials(c -> c.add(spDecryption))
                .assertingPartyMetadata(party -> party
                        .entityId(view.idpEntityId())
                        .singleSignOnServiceLocation(view.idpSsoUrl())
                        .singleSignOnServiceBinding(Saml2MessageBinding.REDIRECT)
                        .wantAuthnRequestsSigned(true)
                        .verificationX509Credentials(c -> c.add(idpVerification)));

        if (view.nameIdFormat() != null && !view.nameIdFormat().isBlank()) {
            builder.nameIdFormat(view.nameIdFormat());
        }
        return builder.build();
    }

    private DataSource dataSource(TenantDescriptor tenant) {
        return pools.primaryFor(tenant);
    }

    /**
     * Resolves the current servlet request's public base URL when it satisfies HTTPS (or loopback HTTP) rules
     * accepted by {@link SamlIdpConfigService}; returns {@code null} otherwise so the service falls back safely.
     */
    static String currentRequestPublicBaseUrl() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes servletAttrs)) {
            return null;
        }
        return safePublicBaseUrl(servletAttrs.getRequest());
    }

    static String safePublicBaseUrl(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String scheme = request.getScheme();
        String host = request.getServerName();
        if (scheme == null || host == null || host.isBlank()) {
            return null;
        }
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        String lowerHost = host.toLowerCase(Locale.ROOT);
        boolean loopback = "127.0.0.1".equals(lowerHost) || "localhost".equals(lowerHost);
        if (!"https".equals(lowerScheme) && !("http".equals(lowerScheme) && loopback)) {
            return null;
        }
        int port = request.getServerPort();
        boolean isDefault = ("https".equals(lowerScheme) && port == 443)
                || ("http".equals(lowerScheme) && port == 80);
        StringBuilder sb = new StringBuilder(lowerScheme).append("://").append(host);
        if (!isDefault && port > 0) {
            sb.append(':').append(port);
        }
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && !"/".equals(ctx)) {
            sb.append(ctx);
        }
        return sb.toString();
    }
}
