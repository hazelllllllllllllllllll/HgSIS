package org.hydrogen.web.security;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import jakarta.servlet.http.HttpSession;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.BreakGlassAuthService;
import org.hydrogen.domain.auth.DistrictOidcConfigRepository;
import org.hydrogen.domain.auth.EmailOtpService;
import org.hydrogen.domain.auth.ImpersonationService;
import org.hydrogen.domain.auth.ImpersonationState;
import org.hydrogen.domain.auth.K12SsoProviderService;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.auth.TotpService;
import org.hydrogen.domain.auth.saml.SamlIdpConfigService;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpView;
import org.hydrogen.domain.auth.webauthn.PasskeyService;
import org.hydrogen.domain.auth.webauthn.WebAuthnVerifier;
import org.hydrogen.domain.substitute.SubstituteAccessService;
import org.hydrogen.domain.substitute.SubstituteDayPassService;
import org.hydrogen.web.security.saml.SamlSignInHandler;
import org.hydrogen.web.security.saml.TenantRelyingPartyRegistrationRepository;
import org.hydrogen.web.setup.SetupTokenService;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.opensaml.saml.saml2.core.Assertion;
import org.opensaml.saml.saml2.core.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.saml2.core.Saml2Error;
import org.springframework.security.saml2.core.Saml2ErrorCodes;
import org.springframework.security.saml2.core.Saml2ResponseValidatorResult;
import org.springframework.security.saml2.provider.service.authentication.AbstractSaml2AuthenticationRequest;
import org.springframework.security.saml2.provider.service.authentication.DefaultSaml2AuthenticatedPrincipal;
import org.springframework.security.saml2.provider.service.authentication.OpenSaml5AuthenticationProvider;
import org.springframework.security.saml2.provider.service.authentication.Saml2Authentication;
import org.springframework.security.saml2.provider.service.web.Saml2AuthenticationRequestRepository;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.DelegatingAuthenticationEntryPoint;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.session.DisableEncodeUrlFilter;
import org.springframework.security.web.util.matcher.MediaTypeRequestMatcher;
import org.springframework.http.HttpStatus;

/**
 * Sign-in for the web role: who may reach what, and how they prove who they are.
 *
 * <ul>
 *   <li>Everything needs a finished sign-in except the sign-in pages, the OIDC endpoints, static files and
 *       {@code /healthz}. A browser asking for a page is sent to {@code /sign-in}; anything else gets {@code 401}.
 *   <li>Sign-in methods: the district's OIDC providers ({@link TenantClientRegistrationRepository},
 *       {@link OidcSignInHandler}), email codes and break-glass passwords ({@link SignInController}), with TOTP or a
 *       recovery code as the second factor.
 *   <li>The session holds only JSON ({@link HydrogenSessionConfig}): the user, the CSRF token, an unfinished OIDC
 *       request and a pending second factor, each through its own small repository. Saved requests are off.
 *   <li>CSRF tokens are required on every unsafe method, including {@code POST /ui/privacy-blur} and sign-out.
 *   <li>Every response gets a nonce-based CSP ({@link CspNonceFilter}), {@code nosniff}, {@code X-Frame-Options:
 *       DENY}, a same-origin referrer policy and no-store caching; HSTS on HTTPS.
 *   <li>The signed-in user's id goes into the FERPA access log ({@link AuthenticatedUserAttributeFilter}).
 * </ul>
 *
 * <p>Settings, under {@code hydrogen.auth}: {@code secret-key} (required: 32 random bytes, base64); {@code otp.ttl}
 * (10m), {@code otp.window} (15m), {@code otp.max-per-email} (5), {@code otp.max-per-ip} (20), {@code otp.max-attempts}
 * (5); {@code rate-limit.max-attempts} (30) per {@code rate-limit.window} (5m) for each client address;
 * {@code oidc.discovery-cache-ttl} (15m); {@code break-glass.accounts[n]} ({@link BreakGlassAccount}); and the
 * session settings in {@link HydrogenSessionConfig}. Email codes go out through the {@link OtpDelivery} bean; with
 * none, codes cannot be delivered and a warning is logged for each.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnDataWorkspaceRole
@EnableWebSecurity
@Import({AuthIdentityRepository.class, DistrictOidcConfigRepository.class, ImpersonationService.class, K12SsoProviderService.class})
public class HydrogenSecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(HydrogenSecurityConfig.class);

    /**
     * Public {@link SecurityFilterChain} ({@code @Order(7)}) for the unauthenticated anonymized lottery waitlist
     * status lookup ({@code /lottery/status}, {@code /lottery/status/**}).
     *
     * <p>Follows the {@code @Order(4)} OLR pattern without colliding with {@code @Order(1..6)}: ignores ambient staff
     * authentication via {@link NullSecurityContextRepository}, keeps {@link SessionCsrfTokenRepository} active on
     * POST lookups, and stamps fresh 128-bit CSP nonces via {@link CspNonceFilter}.
     */
    @Bean
    @Order(7)
    SecurityFilterChain publicLotteryStatusSecurityFilterChain(
            HttpSecurity http,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) throws Exception {
        TrustedProxyMatcher trustedProxies = trustedProxiesProvider.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        http
                .securityMatcher("/lottery/status", "/lottery/status/**")
                .securityContext(c -> c.securityContextRepository(new NullSecurityContextRepository()))
                .requestCache(c -> c.requestCache(new NullRequestCache()))
                .csrf(c -> c.csrfTokenRepository(new SessionCsrfTokenRepository()))
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .logout(l -> l.disable())
                .headers(h -> h
                        .frameOptions(f -> f.deny())
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)))
                .authorizeHttpRequests(a -> a
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers("/lottery/status", "/lottery/status/**").permitAll()
                        .anyRequest().denyAll())
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                .addFilterBefore(new CspNonceFilter(), HeaderWriterFilter.class);
        return http.build();
    }

    @Bean
    SecurityFilterChain hydrogenSecurityFilterChain(
            HttpSecurity http,
            AuthUserSecurityContextRepository contexts,
            TenantClientRegistrationRepository registrations,
            OidcSignInHandler oidcHandler,
            TrustedProxyMatcher trustedProxies,
            Environment environment,
            TenantPoolManager pools,
            Clock hydrogenAuthClock,
            ObjectProvider<SubstituteDayPassService> substitutePasses,
            ObjectProvider<SubstituteAccessService> substituteAccess,
            ObjectProvider<ImpersonationService> impersonationServices,
            ObjectProvider<SamlIdpConfigService> samlConfigs,
            TenantRelyingPartyRegistrationRepository samlRegistrations,
            SamlSignInHandler samlHandler,
            @Value("${hydrogen.setup.enabled:false}") boolean setupEnabled) throws Exception {
        boolean conformance = environment.acceptsProfiles(Profiles.of("conformance"));
        ImpersonationService impersonationService = impersonationServices.getIfAvailable();
        http
                .securityContext(c -> c.securityContextRepository(contexts))
                .requestCache(c -> c.requestCache(new NullRequestCache()))
                .csrf(c -> {
                    c.csrfTokenRepository(new SessionCsrfTokenRepository());
                    c.ignoringRequestMatchers(
                            "/api/webhooks/fees/**",
                            "/webhooks/substitutes/imports/*",
                            "/webhooks/twilio/sms-inbound",
                            "/webhooks/twilio/status",
                            "/webhooks/transport/scans/*",
                            "/login/saml2/sso/**");
                    if (setupEnabled) {
                        // First-run setup runs before any district or session database exists and is gated by
                        // SetupTokenService's 256-bit POST body token.
                        c.ignoringRequestMatchers("/setup", "/setup/**");
                    }
                })
                .sessionManagement(s -> s.sessionFixation(f -> f.newSession()))
                .headers(h -> h
                        .frameOptions(f -> f.deny())
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN))
                        .addHeaderWriter((req, res) -> {
                            String path = req.getRequestURI();
                            String ctx = req.getContextPath();
                            if (path != null && ctx != null && !ctx.isEmpty() && path.startsWith(ctx)) {
                                path = path.substring(ctx.length());
                            }
                            if ("/federation/lms-launch".equals(path)) {
                                res.setHeader("Referrer-Policy", "no-referrer");
                            }
                        }))
                .authorizeHttpRequests(a -> {
                    // An ASYNC dispatch continues a request already authorized on its REQUEST dispatch (an SSE
                    // stream finishing); district routing binds no district on it, so the session cannot be
                    // read there. ERROR dispatches render the error page for a request already decided.
                    a.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll();
                    a.requestMatchers("/", "/sign-in", "/sign-in/**", "/portal/activate", "/assets/**", "/css/**", "/js/**", "/img/**", "/healthz", "/favicon.ico", "/error")
                            .permitAll();
                    a.requestMatchers(HttpMethod.GET,
                                    "/branding/**",
                                    "/federation/lms-launch",
                                    "/auth/k12/*/start",
                                    "/auth/k12/*/callback",
                                    "/saml2/service-provider-metadata/**",
                                    "/saml2/metadata/**",
                                    "/saml2/authenticate/**")
                            .permitAll();
                    a.requestMatchers(HttpMethod.POST,
                                    "/api/webhooks/fees/**",
                                    "/webhooks/substitutes/imports/*",
                                    "/webhooks/twilio/sms-inbound",
                                    "/webhooks/twilio/status",
                                    "/webhooks/transport/scans/*",
                                    "/login/saml2/sso/**")
                            .permitAll();
                    if (setupEnabled) {
                        a.requestMatchers("/setup", "/setup/**").permitAll();
                    }
                    if (conformance) {
                        a.requestMatchers("/_conformance/otp", "/_conformance/dev-sign-in").permitAll();
                    }
                    applySubstituteRules(a);
                    // ROLE_USER, not just "authenticated": a substitute Day Pass is authenticated too, but holds
                    // only ROLE_SUB_PASS, so every route above this line's exceptions answers 403 for a pass.
                    a.anyRequest().hasAuthority("ROLE_USER");
                })
                .oauth2Login(o -> o
                        .loginPage("/sign-in")
                        .clientRegistrationRepository(registrations)
                        .authorizedClientRepository(new DiscardingAuthorizedClientRepository())
                        .authorizationEndpoint(e -> e
                                .authorizationRequestRepository(new JsonSessionAuthorizationRequestRepository())
                                .authorizationRequestResolver(new KnownRegistrationsOnly(registrations)))
                        .successHandler(oidcHandler)
                        .failureHandler(oidcHandler))
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .logout(l -> l
                        .logoutUrl("/sign-out")
                        .logoutSuccessUrl("/sign-in")
                        .addLogoutHandler((req, res, auth) -> {
                            if (impersonationService == null) {
                                return;
                            }
                            Optional<ImpersonationState> active = AuthUserSecurityContextRepository.peekImpersonation(req);
                            Optional<TenantDescriptor> tenant = TenantContext.current();
                            if (active.isPresent() && tenant.isPresent()) {
                                try {
                                    impersonationService.endImpersonation(
                                            pools.primaryFor(tenant.get()),
                                            active.get().sessionRowId(),
                                            "signed_out",
                                            active.get().realUserId());
                                } catch (RuntimeException e) {
                                    log.warn("Could not stamp impersonation session {} as signed_out",
                                            active.get().sessionRowId(), e);
                                }
                            }
                        })
                        .invalidateHttpSession(true)
                        .deleteCookies(HydrogenSessionConfig.COOKIE_NAME, "LMS_JSESSIONID"))
                .exceptionHandling(e -> e.authenticationEntryPoint(entryPoint()))
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                .addFilterBefore(new CspNonceFilter(), HeaderWriterFilter.class)
                .addFilterAfter(
                        new AuthenticatedUserAttributeFilter(pools, impersonationService),
                        AnonymousAuthenticationFilter.class);
        if (samlConfigs.getIfAvailable() != null) {
            OpenSaml5AuthenticationProvider samlProvider = buildSamlAuthenticationProvider(samlRegistrations);
            http
                    .saml2Login(s -> s
                            .loginPage("/sign-in")
                            .relyingPartyRegistrationRepository(samlRegistrations)
                            .authenticationManager(new ProviderManager(samlProvider))
                            .successHandler(samlHandler)
                            .failureHandler(samlHandler))
                    .saml2Metadata(Customizer.withDefaults());
        }
        SubstituteDayPassService passes = substitutePasses.getIfAvailable();
        SubstituteAccessService accessService = substituteAccess.getIfAvailable();
        if (passes != null && accessService != null) {
            // Live Day Pass revocation / expiry, then the route guard for substitute-only accounts.
            http.addFilterAfter(new SubPassValidationFilter(pools, passes), AuthenticatedUserAttributeFilter.class)
                    .addFilterAfter(new SubstituteOnlyAccountFilter(pools, accessService, hydrogenAuthClock),
                            SubPassValidationFilter.class);
        }
        return http.build();
    }

    /**
     * The substitute routes. {@code /sub} (code entry), {@code /sub/redeem} and {@code /sub/pass/**} are public (a Day
     * Pass is proved there); the console, sign-out and Privacy Blur take a Day Pass ({@code ROLE_SUB_PASS}) or a
     * signed-in user. Call before {@code anyRequest()}, which must require {@code ROLE_USER}.
     */
    public static void applySubstituteRules(
            AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry a) {
        a.requestMatchers("/sub", "/sub/redeem", "/sub/pass/**").permitAll();
        a.requestMatchers("/sub/console", "/sub/console/**", "/sub/sign-out", "/ui/privacy-blur")
                .hasAnyAuthority(SubPassAuthentication.AUTHORITY, "ROLE_USER");
    }

    @Bean
    Clock hydrogenAuthClock() {
        return Clock.systemUTC();
    }

    @Bean
    AuthSecrets authSecrets(
            @Value("${hydrogen.auth.secret-key:}") String secretKey,
            @Value("${hydrogen.setup.enabled:false}") boolean setupEnabled,
            @Value("${hydrogen.tenancy.mode:}") String tenancyMode,
            @Value("${hydrogen.setup.token-file:}") String setupTokenFile) {
        if ((secretKey == null || secretKey.isBlank())
                && setupEnabled
                && (tenancyMode == null || tenancyMode.isBlank())
                && !SetupTokenService.isLocked(setupTokenFile)) {
            log.info("First-run setup mode: using an ephemeral AuthSecrets key until tenancy is configured");
            byte[] ephemeral = new byte[AuthSecrets.KEY_BYTES];
            new SecureRandom().nextBytes(ephemeral);
            return new AuthSecrets(ephemeral);
        }
        return AuthSecrets.fromBase64(secretKey);
    }

    @Bean
    AuthUserSecurityContextRepository authUserSecurityContextRepository(
            Clock hydrogenAuthClock,
            @Value("${hydrogen.auth.session.max-lifetime:12h}") Duration maxLifetime) {
        return new AuthUserSecurityContextRepository(hydrogenAuthClock, maxLifetime);
    }

    @Bean
    SignInSessions signInSessions(AuthUserSecurityContextRepository contexts, Clock hydrogenAuthClock) {
        return new SignInSessions(contexts, hydrogenAuthClock);
    }

    @Bean
    TenantClientRegistrationRepository tenantClientRegistrationRepository(TenantPoolManager pools,
            DistrictOidcConfigRepository configs, AuthSecrets secrets, Clock hydrogenAuthClock,
            @Value("${hydrogen.auth.oidc.discovery-cache-ttl:15m}") Duration ttl) {
        return new TenantClientRegistrationRepository(pools, configs, secrets, ttl, hydrogenAuthClock);
    }

    @Bean
    TotpService totpService(AuthSecrets secrets, Clock hydrogenAuthClock) {
        return new TotpService(secrets, hydrogenAuthClock);
    }

    @Bean
    WebAuthnVerifier webAuthnVerifier() {
        return new WebAuthnVerifier();
    }

    @Bean
    PasskeyService passkeyService(
            AuthSecrets secrets,
            AuthIdentityRepository identities,
            TotpService totp,
            WebAuthnVerifier verifier,
            Clock hydrogenAuthClock) {
        return new PasskeyService(secrets, identities, totp, verifier, hydrogenAuthClock);
    }

    @Bean
    WebAuthnOriginResolver webAuthnOriginResolver(
            @Value("${hydrogen.auth.webauthn.allow-http-localhost:false}") boolean allowHttpLocalhost,
            @Value("${hydrogen.auth.webauthn.dev-rp-id:}") String devRpId) {
        return new WebAuthnOriginResolver(allowHttpLocalhost, devRpId);
    }

    @Bean
    EmailOtpService emailOtpService(AuthSecrets secrets, AuthIdentityRepository identities,
            ObjectProvider<OtpDelivery> delivery,
            @Value("${hydrogen.auth.otp.ttl:10m}") Duration ttl,
            @Value("${hydrogen.auth.otp.window:15m}") Duration window,
            @Value("${hydrogen.auth.otp.max-per-email:5}") int maxPerEmail,
            @Value("${hydrogen.auth.otp.max-per-ip:20}") int maxPerIp,
            @Value("${hydrogen.auth.otp.max-attempts:5}") int maxAttempts) {
        OtpDelivery sender = delivery.getIfAvailable(() -> (district, email, code) ->
                log.warn("No OtpDelivery bean is configured: a sign-in code for a user of district {} was not sent", district));
        return new EmailOtpService(secrets, identities, sender,
                new EmailOtpService.Settings(ttl, window, maxPerEmail, maxPerIp, maxAttempts));
    }

    @Bean
    BreakGlassAuthService breakGlassAuthService(Environment environment, AuthIdentityRepository identities, TotpService totp) {
        Map<String, String> hashes = breakGlassHashes(environment);
        PasswordEncoder encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        // Checked for an address with no account, so a refusal takes about as long either way (Argon2id, like real hashes).
        String decoy = "{argon2}" + Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8().encode("hydrogen-break-glass-decoy");
        return new BreakGlassAuthService(
                (district, email) -> Optional.ofNullable(hashes.get(district + "|" + email)),
                (raw, hash) -> encoder.matches(raw, hash == null ? decoy : hash),
                identities,
                totp);
    }

    @Bean
    SignInRateLimiter signInRateLimiter(Clock hydrogenAuthClock) {
        return new SignInRateLimiter(hydrogenAuthClock);
    }

    @Bean
    SignInRateLimiter.Limit signInAttemptLimit(
            @Value("${hydrogen.auth.rate-limit.max-attempts:30}") int max,
            @Value("${hydrogen.auth.rate-limit.window:5m}") Duration window) {
        return new SignInRateLimiter.Limit(max, window);
    }

    @Bean
    OidcSignInHandler oidcSignInHandler(TenantPoolManager pools, TenantClientRegistrationRepository registrations,
            AuthIdentityRepository identities, TotpService totp, SignInSessions sessions) {
        return new OidcSignInHandler(pools, registrations, identities, totp, sessions);
    }

    @Bean
    TenantRelyingPartyRegistrationRepository tenantRelyingPartyRegistrationRepository(
            TenantPoolManager pools,
            ObjectProvider<SamlIdpConfigService> samlConfigs,
            Clock hydrogenAuthClock,
            @Value("${hydrogen.auth.saml.cache-ttl:15m}") Duration ttl) {
        return new TenantRelyingPartyRegistrationRepository(
                pools, samlConfigs.getIfAvailable(), ttl, hydrogenAuthClock);
    }

    @Bean
    SamlSignInHandler samlSignInHandler(
            TenantPoolManager pools,
            TenantRelyingPartyRegistrationRepository samlRegistrations,
            AuthIdentityRepository identities,
            SignInSessions sessions) {
        return new SamlSignInHandler(pools, samlRegistrations, identities, sessions);
    }

    @Bean
    Saml2AuthenticationRequestRepository<AbstractSaml2AuthenticationRequest> saml2AuthenticationRequestRepository(
            Clock hydrogenAuthClock) {
        return new TenantSaml2AuthenticationRequestRepository(hydrogenAuthClock);
    }

    private static OpenSaml5AuthenticationProvider buildSamlAuthenticationProvider(
            TenantRelyingPartyRegistrationRepository samlRegistrations) {
        OpenSaml5AuthenticationProvider provider = new OpenSaml5AuthenticationProvider();
        provider.setResponseValidator(OpenSaml5AuthenticationProvider.ResponseValidator.withDefaults(responseToken -> {
            Response samlResponse = responseToken.getResponse();
            String regId = responseToken.getToken().getRelyingPartyRegistration().getRegistrationId();
            Optional<SamlIdpView> viewOpt = samlRegistrations.currentDistrictProvider(regId);
            if (viewOpt.isEmpty()) {
                return Saml2ResponseValidatorResult.failure(new Saml2Error(
                        Saml2ErrorCodes.RELYING_PARTY_REGISTRATION_NOT_FOUND,
                        "SAML identity provider is unavailable for this district."));
            }
            SamlIdpView view = viewOpt.get();
            if (view.requireSignedResponses() && !samlResponse.isSigned()) {
                return Saml2ResponseValidatorResult.failure(new Saml2Error(
                        Saml2ErrorCodes.INVALID_SIGNATURE,
                        "SAML Response must be signed."));
            }
            if (view.wantAssertionsSigned()) {
                List<Assertion> assertions = samlResponse.getAssertions();
                if (assertions == null || assertions.isEmpty() || assertions.stream().anyMatch(a -> !a.isSigned())) {
                    return Saml2ResponseValidatorResult.failure(new Saml2Error(
                            Saml2ErrorCodes.INVALID_SIGNATURE,
                            "SAML Assertion must be signed."));
                }
            }
            return Saml2ResponseValidatorResult.success();
        }));
        var defaultConverter = OpenSaml5AuthenticationProvider.createDefaultResponseAuthenticationConverter();
        provider.setResponseAuthenticationConverter(responseToken -> {
            Saml2Authentication auth = defaultConverter.convert(responseToken);
            if (auth != null
                    && auth.getPrincipal() instanceof DefaultSaml2AuthenticatedPrincipal principal
                    && (principal.getRelyingPartyRegistrationId() == null
                            || principal.getRelyingPartyRegistrationId().isBlank())) {
                principal.setRelyingPartyRegistrationId(
                        responseToken.getToken().getRelyingPartyRegistration().getRegistrationId());
            }
            return auth;
        });
        return provider;
    }

    /** {@code district|email} to hash. Only Argon2 and BCrypt hashes are accepted, so a typo cannot store a password in the clear. */
    static Map<String, String> breakGlassHashes(Environment environment) {
        List<BreakGlassAccount> accounts = Binder.get(environment)
                .bind("hydrogen.auth.break-glass.accounts", Bindable.listOf(BreakGlassAccount.class))
                .orElse(List.of());
        Map<String, String> hashes = new LinkedHashMap<>();
        for (BreakGlassAccount account : accounts) {
            if (account.district() == null || account.email() == null || account.passwordHash() == null) {
                throw new IllegalArgumentException("Each hydrogen.auth.break-glass.accounts entry needs district, email and password-hash");
            }
            String hash = account.passwordHash().trim();
            if (!hash.startsWith("{argon2}") && !hash.startsWith("{bcrypt}")) {
                throw new IllegalArgumentException("hydrogen.auth.break-glass password-hash for " + account.email()
                        + " must be an {argon2} or {bcrypt} hash");
            }
            hashes.put(account.district().trim() + "|" + EmailOtpService.normalize(account.email()), hash);
        }
        return Map.copyOf(hashes);
    }

    private static AuthenticationEntryPoint entryPoint() {
        MediaTypeRequestMatcher browser = new MediaTypeRequestMatcher(MediaType.TEXT_HTML);
        browser.setIgnoredMediaTypes(java.util.Set.of(MediaType.ALL));
        return DelegatingAuthenticationEntryPoint.builder()
                .addEntryPointFor(new LoginUrlAuthenticationEntryPoint("/sign-in"), browser)
                .defaultEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                .build();
    }

    /** An unknown or disabled registration id is not a sign-in start: the request continues and is refused normally. */
    static final class KnownRegistrationsOnly implements OAuth2AuthorizationRequestResolver {

        private final DefaultOAuth2AuthorizationRequestResolver delegate;

        KnownRegistrationsOnly(ClientRegistrationRepository registrations) {
            this.delegate = new DefaultOAuth2AuthorizationRequestResolver(registrations, "/oauth2/authorization");
            this.delegate.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        }

        @Override
        public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
            try {
                return delegate.resolve(request);
            } catch (IllegalArgumentException unknownRegistration) {
                return null;
            }
        }

        @Override
        public OAuth2AuthorizationRequest resolve(HttpServletRequest request, String clientRegistrationId) {
            try {
                return delegate.resolve(request, clientRegistrationId);
            } catch (IllegalArgumentException unknownRegistration) {
                return null;
            }
        }
    }

    /** Hydrogen uses OIDC only to sign in, so the provider's access token is not kept anywhere. */
    static final class DiscardingAuthorizedClientRepository implements OAuth2AuthorizedClientRepository {

        @Override
        public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(String clientRegistrationId, Authentication principal,
                HttpServletRequest request) {
            return null;
        }

        @Override
        public void saveAuthorizedClient(OAuth2AuthorizedClient authorizedClient, Authentication principal,
                HttpServletRequest request, HttpServletResponse response) {}

        @Override
        public void removeAuthorizedClient(String clientRegistrationId, Authentication principal, HttpServletRequest request,
                HttpServletResponse response) {}
    }

    /**
     * Tenant-isolated, one-time-use SAML 2.0 AuthnRequest repository stored in bounded memory rather than Java
     * session serialization, staying strictly compatible with {@code JsonSessionAttributeCodec} and cross-site
     * {@code SameSite=Lax} IdP POST callbacks.
     */
    static final class TenantSaml2AuthenticationRequestRepository
            implements Saml2AuthenticationRequestRepository<AbstractSaml2AuthenticationRequest> {

        private static final String SESSION_KEY_ATTR = "hydrogen.saml2.authnRequestKey";
        private static final Duration REQUEST_TTL = Duration.ofMinutes(10);
        private static final int MAX_ENTRIES = 4096;

        private record StoredRequest(AbstractSaml2AuthenticationRequest request, java.time.Instant createdAt) {}

        private final Clock clock;
        private final Map<String, StoredRequest> entries = new ConcurrentHashMap<>();

        TenantSaml2AuthenticationRequestRepository(Clock clock) {
            this.clock = clock;
        }

        @Override
        public AbstractSaml2AuthenticationRequest loadAuthenticationRequest(HttpServletRequest request) {
            String slug = currentTenantSlug();
            if (slug == null) {
                return null;
            }
            String relayKey = relayStateKey(slug, request);
            if (relayKey != null) {
                AbstractSaml2AuthenticationRequest found = lookupFresh(relayKey, false);
                if (found != null) {
                    return found;
                }
            }
            String sessionKey = sessionKey(slug, request);
            if (sessionKey != null) {
                return lookupFresh(sessionKey, false);
            }
            return null;
        }

        @Override
        public void saveAuthenticationRequest(
                AbstractSaml2AuthenticationRequest authenticationRequest,
                HttpServletRequest request,
                HttpServletResponse response) {
            String slug = currentTenantSlug();
            if (slug == null) {
                return;
            }
            if (authenticationRequest == null) {
                removeAuthenticationRequest(request, response);
                return;
            }
            java.time.Instant now = clock.instant();
            if (entries.size() >= MAX_ENTRIES) {
                entries.entrySet().removeIf(e -> !now.isBefore(e.getValue().createdAt().plus(REQUEST_TTL)));
            }
            StoredRequest stored = new StoredRequest(authenticationRequest, now);
            String relayState = authenticationRequest.getRelayState();
            if (relayState != null && !relayState.isBlank()) {
                entries.put(slug + "|rs|" + relayState, stored);
            }
            String idKey = slug + "|id|" + authenticationRequest.getId();
            entries.put(idKey, stored);
            request.getSession(true).setAttribute(SESSION_KEY_ATTR, idKey);
        }

        @Override
        public AbstractSaml2AuthenticationRequest removeAuthenticationRequest(
                HttpServletRequest request, HttpServletResponse response) {
            String slug = currentTenantSlug();
            if (slug == null) {
                return null;
            }
            AbstractSaml2AuthenticationRequest removed = null;
            String relayKey = relayStateKey(slug, request);
            if (relayKey != null) {
                removed = lookupFresh(relayKey, true);
            }
            HttpSession session = request.getSession(false);
            if (session != null) {
                Object raw = session.getAttribute(SESSION_KEY_ATTR);
                session.removeAttribute(SESSION_KEY_ATTR);
                if (raw instanceof String key && key.startsWith(slug + "|")) {
                    AbstractSaml2AuthenticationRequest bySession = lookupFresh(key, true);
                    if (removed == null) {
                        removed = bySession;
                    }
                }
            }
            if (removed != null && removed.getId() != null) {
                entries.remove(slug + "|id|" + removed.getId());
            }
            if (removed != null && removed.getRelayState() != null && !removed.getRelayState().isBlank()) {
                entries.remove(slug + "|rs|" + removed.getRelayState());
            }
            return removed;
        }

        private AbstractSaml2AuthenticationRequest lookupFresh(String key, boolean remove) {
            StoredRequest entry = remove ? entries.remove(key) : entries.get(key);
            if (entry == null) {
                return null;
            }
            if (!clock.instant().isBefore(entry.createdAt().plus(REQUEST_TTL))) {
                entries.remove(key);
                return null;
            }
            return entry.request();
        }

        private static String relayStateKey(String slug, HttpServletRequest request) {
            String relayState = request.getParameter("RelayState");
            return (relayState != null && !relayState.isBlank()) ? slug + "|rs|" + relayState : null;
        }

        private static String sessionKey(String slug, HttpServletRequest request) {
            HttpSession session = request.getSession(false);
            if (session == null) {
                return null;
            }
            Object raw = session.getAttribute(SESSION_KEY_ATTR);
            return (raw instanceof String key && key.startsWith(slug + "|")) ? key : null;
        }

        private static String currentTenantSlug() {
            return TenantContext.current().map(TenantDescriptor::slug).orElse(null);
        }
    }
}
