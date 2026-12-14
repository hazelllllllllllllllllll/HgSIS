package org.hydrogen.webhooks.delivery;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Offline cutover check for legacy webhook endpoints before moving a district onto Hydrogen's egress policy.
 *
 * <p>Hydrogen's default production policy allows HTTPS on port {@code 443} only. This audit inspects endpoint URLs
 * without making network or DNS calls and reports every endpoint that requires operator action before cutover — in
 * particular, valid HTTPS endpoints on non-443 ports that need an explicit {@code withAllowedPort(port)} grant, as
 * well as non-HTTPS, userinfo-bearing, or malformed URLs.
 */
public final class WebhookCutoverAudit {

    public enum FindingKind {
        NON_443_PORT,
        SCHEME_NOT_HTTPS,
        USERINFO_OR_FRAGMENT,
        MALFORMED_URL
    }

    public record Endpoint(String id, String url) {
        public Endpoint {
            Objects.requireNonNull(id, "id");
        }
    }

    public record Finding(String endpointId, String url, FindingKind kind, Integer port, String guidance) {
        public Finding {
            Objects.requireNonNull(endpointId, "endpointId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(guidance, "guidance");
        }
    }

    private final WebhookEgressPolicy policy;

    public WebhookCutoverAudit(WebhookEgressPolicy policy) {
        this.policy = Objects.requireNonNull(policy, "policy");
    }

    public static WebhookCutoverAudit production() {
        return new WebhookCutoverAudit(WebhookEgressPolicy.production());
    }

    /** Audits {@code endpoints} offline (no DNS or network I/O) and returns findings in input order. */
    public List<Finding> audit(Collection<Endpoint> endpoints) {
        Objects.requireNonNull(endpoints, "endpoints");
        List<Finding> findings = new ArrayList<>();
        for (Endpoint endpoint : endpoints) {
            Objects.requireNonNull(endpoint, "endpoint");
            auditOne(endpoint, findings);
        }
        return List.copyOf(findings);
    }

    private void auditOne(Endpoint endpoint, List<Finding> findings) {
        String raw = endpoint.url();
        if (raw == null || raw.isBlank() || raw.length() > WebhookUrlGuard.MAX_URL_LENGTH) {
            findings.add(new Finding(endpoint.id(), raw, FindingKind.MALFORMED_URL, null,
                    "Replace blank or oversized webhook URL before cutover."));
            return;
        }
        URI uri;
        try {
            uri = new URI(raw.trim());
        } catch (URISyntaxException e) {
            findings.add(new Finding(endpoint.id(), raw, FindingKind.MALFORMED_URL, null,
                    "Fix malformed webhook URL syntax before cutover."));
            return;
        }
        String scheme = uri.getScheme();
        if (scheme == null || !"https".equals(scheme.toLowerCase(Locale.ROOT))) {
            findings.add(new Finding(endpoint.id(), raw, FindingKind.SCHEME_NOT_HTTPS, null,
                    "Upgrade webhook endpoint to https:// before cutover."));
            return;
        }
        if (uri.getRawUserInfo() != null
                || (uri.getRawAuthority() != null && uri.getRawAuthority().indexOf('@') >= 0)
                || uri.getRawFragment() != null
                || raw.indexOf('#') >= 0) {
            findings.add(new Finding(endpoint.id(), raw, FindingKind.USERINFO_OR_FRAGMENT, null,
                    "Remove embedded credentials or URL fragments before cutover."));
            return;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            findings.add(new Finding(endpoint.id(), raw, FindingKind.MALFORMED_URL, null,
                    "Specify a valid public HTTPS hostname before cutover."));
            return;
        }
        int port = uri.getPort() == -1 ? 443 : uri.getPort();
        if (port < 1 || port > 65535) {
            findings.add(new Finding(endpoint.id(), raw, FindingKind.MALFORMED_URL, port,
                    "Fix out-of-range port number before cutover."));
            return;
        }
        if (!policy.isAllowedPort(port)) {
            findings.add(new Finding(endpoint.id(), raw, FindingKind.NON_443_PORT, port,
                    "Endpoint uses non-standard port " + port
                            + "; move it to 443 or allow it explicitly via WebhookEgressPolicy.withAllowedPort(" + port + ")."));
        }
    }
}
