package org.hydrogen.web.operator;

import jakarta.servlet.DispatcherType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.CspNonceFilter;
import org.hydrogen.web.security.PublicOriginFilter;
import org.hydrogen.web.security.SessionCsrfTokenRepository;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.session.DisableEncodeUrlFilter;

/**
 * Isolated {@link SecurityFilterChain} ({@code @Order(9)}) for the Global Vendor Operator
 * Licensing Console ({@code /operator}, {@code /operator/**}).
 *
 * <p>Uses {@link NullSecurityContextRepository} so vendor operator actions are strictly separated
 * from district staff sessions. Keeps nonce-based CSP ({@link CspNonceFilter}),
 * {@code X-Frame-Options: DENY}, {@code Referrer-Policy: no-referrer}, and synchronizer CSRF
 * ({@link SessionCsrfTokenRepository}). Authentication is enforced by
 * {@link OperatorLicensingController} via the plain-string session attribute
 * {@link #OPERATOR_AUTH_ATTR} so the session stays strictly compatible with
 * {@code JsonSessionAttributeCodec}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnDataWorkspaceRole
public class OperatorSecurityConfig {

    /** Plain-string session attribute marking a verified vendor operator session (JSON-codec safe). */
    public static final String OPERATOR_AUTH_ATTR = "HYDROGEN_OPERATOR_AUTH";

    /** Plain-string session attribute storing operator sign-in epoch millis for 8-hour expiry (JSON-codec safe). */
    public static final String OPERATOR_AUTH_AT_ATTR = "HYDROGEN_OPERATOR_AUTH_AT";

    /** Plain-string attribute value stored in {@link #OPERATOR_AUTH_ATTR} after operator sign-in. */
    public static final String OPERATOR_AUTH_VALUE = "vendor-operator";

    /** Local dev/conformance fallback key used only when the {@code conformance} profile is active. */
    public static final String CONFORMANCE_DEFAULT_KEY = "conformance-operator-key";

    @Bean
    @Order(9)
    SecurityFilterChain operatorSecurityFilterChain(
            HttpSecurity http,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) throws Exception {
        TrustedProxyMatcher trustedProxies = trustedProxiesProvider.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        http
                .securityMatcher("/operator", "/operator/**")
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
                        .requestMatchers(
                                "/operator",
                                "/operator/sign-in",
                                "/operator/sign-out",
                                "/operator/licenses",
                                "/operator/licenses/**")
                        .permitAll()
                        .anyRequest().denyAll())
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                .addFilterBefore(new CspNonceFilter(), HeaderWriterFilter.class);
        return http.build();
    }

    /**
     * Resolves the effective vendor operator key:
     * <ol>
     *   <li>{@code hydrogen.operator.api-key} when non-blank;</li>
     *   <li>{@value #CONFORMANCE_DEFAULT_KEY} when the {@code conformance} Spring profile is active;</li>
     *   <li>{@code null} otherwise (fail closed with {@code 404 Not Found} on all {@code /operator/**} routes).</li>
     * </ol>
     */
    public static String resolveEffectiveOperatorKey(String configuredKey, Environment environment) {
        if (configuredKey != null && !configuredKey.isBlank()) {
            return configuredKey.trim();
        }
        if (environment != null && environment.acceptsProfiles(Profiles.of("conformance"))) {
            return CONFORMANCE_DEFAULT_KEY;
        }
        return null;
    }

    /** Returns {@code true} only when running under the {@code conformance} profile with no explicit key set. */
    public static boolean isConformanceDefaultKeyActive(String configuredKey, Environment environment) {
        return (configuredKey == null || configuredKey.isBlank())
                && environment != null
                && environment.acceptsProfiles(Profiles.of("conformance"));
    }

    /** Constant-time SHA-256 digest comparison so neither key bytes nor key length leak. */
    public static boolean matchesOperatorKey(String expectedKey, String submittedKey) {
        if (expectedKey == null || expectedKey.isBlank() || submittedKey == null || submittedKey.isBlank()) {
            return false;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] expectedHash = md.digest(expectedKey.getBytes(StandardCharsets.UTF_8));
            byte[] actualHash = md.digest(submittedKey.trim().getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(expectedHash, actualHash);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Resolves an authenticated vendor operator email from a configured Zero-Trust Identity Proxy header
     * (e.g., Cloudflare Access {@code Cf-Access-Authenticated-User-Email} or Entra ID
     * {@code X-MS-CLIENT-PRINCIPAL-NAME}) strictly when BOTH {@code hydrogen.operator.trusted-idp-header}
     * and {@code hydrogen.operator.trusted-idp-emails} are explicitly configured and the header matches
     * an allowlisted operator email.
     */
    public static String resolveTrustedIdpOperatorEmail(
            jakarta.servlet.http.HttpServletRequest request,
            String trustedHeaderName,
            java.util.Set<String> allowlistedEmails) {
        if (request == null
                || trustedHeaderName == null || trustedHeaderName.isBlank()
                || allowlistedEmails == null || allowlistedEmails.isEmpty()) {
            return null;
        }
        String raw = request.getHeader(trustedHeaderName.trim());
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return allowlistedEmails.contains(normalized) ? normalized : null;
    }

    public static java.util.Set<String> parseAllowlistedEmails(String rawCsv) {
        if (rawCsv == null || rawCsv.isBlank()) {
            return java.util.Set.of();
        }
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String part : rawCsv.split("[,;\\s]+")) {
            String clean = part.trim().toLowerCase(java.util.Locale.ROOT);
            if (!clean.isEmpty() && clean.contains("@")) {
                out.add(clean);
            }
        }
        return java.util.Set.copyOf(out);
    }
}
