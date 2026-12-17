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
import org.hydrogen.domain.auth.webauthn.PasskeyService;
import org.hydrogen.domain.auth.webauthn.WebAuthnVerifier;
import org.hydrogen.domain.substitute.SubstituteAccessService;
import org.hydrogen.domain.substitute.SubstituteDayPassService;
import org.hydrogen.web.setup.SetupTokenService;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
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
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.DelegatingAuthenticationEntryPoint;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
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
                            "/webhooks/transport/scans/*");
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
                    a.requestMatchers("/", "/sign-in", "/sign-in/**", "/portal/activate", "/css/**", "/js/**", "/img/**", "/healthz", "/favicon.ico", "/error")
                            .permitAll();
                    a.requestMatchers(HttpMethod.GET, "/federation/lms-launch", "/auth/k12/*/start", "/auth/k12/*/callback").permitAll();
                    a.requestMatchers(HttpMethod.POST,
                                    "/api/webhooks/fees/**",
                                    "/webhooks/substitutes/imports/*",
                                    "/webhooks/twilio/sms-inbound",
                                    "/webhooks/twilio/status",
                                    "/webhooks/transport/scans/*")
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
}
