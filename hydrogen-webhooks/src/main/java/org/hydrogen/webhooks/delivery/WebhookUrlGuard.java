package org.hydrogen.webhooks.delivery;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Egress validator for webhook URLs (SSRF defence). Run it on save and again immediately before every send.
 *
 * <p>Order of checks: shape (length, control characters, {@code java.net.URI} parse), scheme, userinfo/fragment,
 * host (IP literals are parsed locally, never resolved; non-canonical numeric forms such as {@code 127.1},
 * {@code 2130706433} or {@code 0x7f000001} are refused; names must be dotted ASCII hostnames), port, then DNS. Every
 * A/AAAA answer must be public: one bad address, an empty answer or a resolver failure rejects the URL (fail closed).
 */
public final class WebhookUrlGuard {

    static final int MAX_URL_LENGTH = 2048;
    private static final int MAX_HOST_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;

    private static final Pattern CANONICAL_IPV4 = Pattern.compile(
            "(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)");
    private static final Pattern NUMERIC_LABEL = Pattern.compile("\\d+|0[xX][0-9a-fA-F]*");

    private final WebhookEgressPolicy policy;
    private final DnsResolver resolver;

    public WebhookUrlGuard(WebhookEgressPolicy policy, DnsResolver resolver) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
    }

    public static WebhookUrlGuard production() {
        return new WebhookUrlGuard(WebhookEgressPolicy.production(), DnsResolver.system());
    }

    public ValidatedTarget validate(String url) throws WebhookUrlRejectedException {
        URI uri = parse(url);

        String scheme = uri.getScheme();
        boolean https = "https".equalsIgnoreCase(scheme);
        boolean http = "http".equalsIgnoreCase(scheme);
        if (!https && !http) {
            throw reject(WebhookUrlRejectedException.Reason.SCHEME_NOT_HTTPS);
        }
        if (uri.getRawUserInfo() != null || (uri.getRawAuthority() != null && uri.getRawAuthority().indexOf('@') >= 0)) {
            throw reject(WebhookUrlRejectedException.Reason.USERINFO_PRESENT);
        }
        if (uri.getRawFragment() != null || url.indexOf('#') >= 0) {
            throw reject(WebhookUrlRejectedException.Reason.FRAGMENT_PRESENT);
        }

        int port = uri.getPort() == -1 ? (https ? 443 : 80) : uri.getPort();
        if (port < 1 || port > 65535) {
            throw reject(WebhookUrlRejectedException.Reason.PORT_NOT_ALLOWED);
        }
        boolean loopbackTestTarget = policy.isLoopbackTestTarget(port);
        if (http && !loopbackTestTarget) {
            throw reject(WebhookUrlRejectedException.Reason.SCHEME_NOT_HTTPS);
        }
        if (!policy.isAllowedPort(port) && !loopbackTestTarget) {
            throw reject(WebhookUrlRejectedException.Reason.PORT_NOT_ALLOWED);
        }

        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isEmpty()) {
            throw reject(WebhookUrlRejectedException.Reason.INVALID_HOST);
        }
        List<InetAddress> addresses = addressesFor(rawHost);

        boolean allLoopback = true;
        for (InetAddress address : addresses) {
            IpClassifier.Category category = IpClassifier.classify(address);
            if (category == IpClassifier.Category.LOOPBACK && loopbackTestTarget) {
                continue;
            }
            allLoopback = false;
            if (category != IpClassifier.Category.PUBLIC) {
                throw reject(WebhookUrlRejectedException.Reason.BLOCKED_ADDRESS);
            }
        }
        // The test opt-in may waive the port check and the https requirement only for pure-loopback targets.
        boolean portOnlyAllowedByTestOptIn = !policy.isAllowedPort(port);
        if ((http || portOnlyAllowedByTestOptIn) && !allLoopback) {
            throw reject(WebhookUrlRejectedException.Reason.BLOCKED_ADDRESS);
        }
        return new ValidatedTarget(uri, rawHost, port, addresses);
    }

    /** True when {@link #validate(String)} accepts the URL. */
    public boolean isAllowed(String url) {
        try {
            validate(url);
            return true;
        } catch (WebhookUrlRejectedException e) {
            return false;
        }
    }

    private URI parse(String url) throws WebhookUrlRejectedException {
        if (url == null || url.isEmpty() || url.length() > MAX_URL_LENGTH) {
            throw reject(WebhookUrlRejectedException.Reason.MALFORMED_URL);
        }
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                throw reject(WebhookUrlRejectedException.Reason.MALFORMED_URL);
            }
        }
        try {
            URI uri = new URI(url);
            if (!uri.isAbsolute() || uri.isOpaque()) {
                throw reject(WebhookUrlRejectedException.Reason.SCHEME_NOT_HTTPS);
            }
            return uri;
        } catch (URISyntaxException e) {
            throw reject(WebhookUrlRejectedException.Reason.MALFORMED_URL);
        }
    }

    private List<InetAddress> addressesFor(String rawHost) throws WebhookUrlRejectedException {
        if (rawHost.startsWith("[")) {
            return List.of(ipv6Literal(rawHost));
        }
        if (rawHost.length() > MAX_HOST_LENGTH) {
            throw reject(WebhookUrlRejectedException.Reason.INVALID_HOST);
        }
        String[] labels = rawHost.split("\\.", -1);
        String lastLabel = labels[labels.length - 1];
        if (NUMERIC_LABEL.matcher(lastLabel).matches()) {
            // Looks like an IP literal. Only the canonical dotted quad is accepted; inet_aton shorthand (127.1),
            // decimal (2130706433), hex (0x7f000001) and octal (0177.0.0.1) forms are refused outright.
            if (!CANONICAL_IPV4.matcher(rawHost).matches()) {
                throw reject(WebhookUrlRejectedException.Reason.NON_CANONICAL_IP_LITERAL);
            }
            return List.of(InetAddress.ofLiteral(rawHost));
        }
        if (labels.length < 2) {
            throw reject(WebhookUrlRejectedException.Reason.INVALID_HOST);
        }
        for (String label : labels) {
            if (!isValidLabel(label)) {
                throw reject(WebhookUrlRejectedException.Reason.INVALID_HOST);
            }
        }
        return resolve(rawHost.toLowerCase(Locale.ROOT));
    }

    private static InetAddress ipv6Literal(String bracketed) throws WebhookUrlRejectedException {
        if (!bracketed.endsWith("]") || bracketed.length() < 4) {
            throw reject(WebhookUrlRejectedException.Reason.INVALID_HOST);
        }
        String inner = bracketed.substring(1, bracketed.length() - 1);
        if (inner.indexOf(':') < 0 || inner.indexOf('%') >= 0) {
            throw reject(WebhookUrlRejectedException.Reason.INVALID_HOST);
        }
        try {
            return InetAddress.ofLiteral(inner);
        } catch (IllegalArgumentException e) {
            throw reject(WebhookUrlRejectedException.Reason.INVALID_HOST);
        }
    }

    private List<InetAddress> resolve(String host) throws WebhookUrlRejectedException {
        InetAddress[] answers;
        try {
            answers = resolver.resolve(host);
        } catch (UnknownHostException | RuntimeException e) {
            throw reject(WebhookUrlRejectedException.Reason.DNS_FAILURE);
        }
        if (answers == null || answers.length == 0) {
            throw reject(WebhookUrlRejectedException.Reason.DNS_FAILURE);
        }
        List<InetAddress> list = new ArrayList<>(answers.length);
        for (InetAddress answer : answers) {
            if (answer == null) {
                throw reject(WebhookUrlRejectedException.Reason.DNS_FAILURE);
            }
            list.add(answer);
        }
        return list;
    }

    private static boolean isValidLabel(String label) {
        int length = label.length();
        if (length == 0 || length > MAX_LABEL_LENGTH || label.charAt(0) == '-' || label.charAt(length - 1) == '-') {
            return false;
        }
        for (int i = 0; i < length; i++) {
            char c = label.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static WebhookUrlRejectedException reject(WebhookUrlRejectedException.Reason reason) {
        return new WebhookUrlRejectedException(reason);
    }
}
