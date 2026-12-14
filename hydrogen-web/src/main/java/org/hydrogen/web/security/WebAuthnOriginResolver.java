package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Derives and validates the WebAuthn Relying Party ID ({@code rpId}) and canonical browser {@code origin}
 * strictly from the active {@link TenantDescriptor} and the {@link PublicOriginFilter}-validated request.
 *
 * <p>Invariants:
 * <ul>
 *   <li>No wildcard or parent-domain {@code rpId}: bound 1:1 to the matched district hostname.</li>
 *   <li>IPv4 and IPv6 literals are always rejected per W3C WebAuthn §5.1.</li>
 *   <li>HTTPS is required by default; HTTP is allowed only for {@code localhost} when
 *       {@code hydrogen.auth.webauthn.allow-http-localhost=true}.</li>
 *   <li>When an HTTP {@code Origin} header is present on POST ceremonies, it must match the canonical
 *       origin byte-for-byte, else {@code 403 Forbidden}.</li>
 * </ul>
 */
public final class WebAuthnOriginResolver {

    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$");
    private static final Pattern VALID_DOMAIN =
            Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$");

    private final boolean allowHttpLocalhost;
    private final String devRpId;

    public WebAuthnOriginResolver(boolean allowHttpLocalhost, String devRpId) {
        this.allowHttpLocalhost = allowHttpLocalhost;
        this.devRpId = devRpId == null || devRpId.isBlank() ? null : normalizeHost(devRpId);
    }

    /** Canonical {@code rpId} and {@code origin} validated for one WebAuthn ceremony request. */
    public record ResolvedOrigin(String rpId, String expectedOrigin) {}

    /** Resolves and strictly validates {@code rpId} and {@code origin} for a ceremony POST request. */
    public ResolvedOrigin resolve(HttpServletRequest request, TenantDescriptor tenant) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(tenant, "tenant");

        String host = normalizeHost(request.getServerName());
        if (host.isEmpty() || host.length() > 255 || isIpLiteral(host) || !VALID_DOMAIN.matcher(host).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Host is not a valid WebAuthn relying party domain.");
        }

        if (!tenant.hostnames().isEmpty()) {
            boolean matched = tenant.hostnames().stream().anyMatch(h -> normalizeHost(h).equals(host));
            if (!matched) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Origin host is not bound to district.");
            }
        } else {
            boolean allowedDevHost = "localhost".equals(host) || (devRpId != null && devRpId.equals(host));
            if (!allowedDevHost) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Origin host is not permitted for WebAuthn.");
            }
        }

        String scheme = request.getScheme() == null ? "" : request.getScheme().trim().toLowerCase(Locale.ROOT);
        boolean schemeOk = "https".equals(scheme)
                || ("http".equals(scheme) && allowHttpLocalhost && "localhost".equals(host));
        if (!schemeOk) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Passkeys require HTTPS.");
        }

        int port = request.getServerPort();
        boolean isDefaultPort = ("https".equals(scheme) && (port == 443 || port <= 0))
                || ("http".equals(scheme) && (port == 80 || port <= 0));
        String expectedOrigin = isDefaultPort ? scheme + "://" + host : scheme + "://" + host + ":" + port;

        String originHeader = request.getHeader("Origin");
        if (originHeader != null && !originHeader.isBlank() && !expectedOrigin.equals(originHeader.trim())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Request Origin header does not match district origin.");
        }

        return new ResolvedOrigin(host, expectedOrigin);
    }

    /** Safe display {@code rpId} for server-rendered account security pages (never throws on local HTTP). */
    public String displayRpId(HttpServletRequest request, TenantDescriptor tenant) {
        String host = normalizeHost(request == null ? null : request.getServerName());
        if (!host.isEmpty() && !isIpLiteral(host) && VALID_DOMAIN.matcher(host).matches()) {
            if (tenant == null || tenant.hostnames().isEmpty()
                    || tenant.hostnames().stream().anyMatch(h -> normalizeHost(h).equals(host))) {
                return host;
            }
        }
        if (tenant != null && !tenant.hostnames().isEmpty()) {
            return normalizeHost(tenant.hostnames().iterator().next());
        }
        return devRpId != null ? devRpId : "localhost";
    }

    static String normalizeHost(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        while (trimmed.endsWith(".")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static boolean isIpLiteral(String host) {
        return host.indexOf(':') >= 0 || host.indexOf('[') >= 0 || host.indexOf(']') >= 0 || IPV4.matcher(host).matches();
    }
}
