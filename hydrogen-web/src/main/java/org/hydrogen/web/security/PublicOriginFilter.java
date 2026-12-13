package org.hydrogen.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Makes the request report the origin the browser used, so OIDC redirect URIs built from it
 * ({@code {baseUrl}/login/oauth2/code/...}) name the district's own host and not the proxy's.
 *
 * <p>Hydrogen runs with {@code server.forward-headers-strategy: none}, so neither Tomcat nor Spring rewrites the
 * request from forwarded headers. This filter does it for the sign-in chain only, and with the same rule as district
 * routing: {@code X-Forwarded-Host} and {@code X-Forwarded-Proto} are believed only from a trusted proxy. The host is
 * then the one district routing resolved the request by.
 */
public final class PublicOriginFilter extends OncePerRequestFilter {

    private final TrustedProxyMatcher trustedProxies;

    public PublicOriginFilter(TrustedProxyMatcher trustedProxies) {
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!trustedProxies.isTrusted(request.getRemoteAddr())) {
            chain.doFilter(request, response);
            return;
        }
        String host = first(request.getHeader("X-Forwarded-Host"));
        String proto = first(request.getHeader("X-Forwarded-Proto"));
        if (host == null && proto == null) {
            chain.doFilter(request, response);
            return;
        }
        String scheme = proto != null && (proto.equalsIgnoreCase("https") || proto.equalsIgnoreCase("http"))
                ? proto.toLowerCase(Locale.ROOT)
                : request.getScheme();
        String hostName = request.getServerName();
        int port = request.getServerPort();
        if (host != null) {
            int colon = host.lastIndexOf(':');
            boolean hasPort = colon > 0 && host.indexOf(']') < colon;
            hostName = hasPort ? host.substring(0, colon) : host;
            port = hasPort ? parsePort(host.substring(colon + 1), scheme) : defaultPort(scheme);
        } else if (proto != null) {
            // Behind IIS ARR (preserveHostHeader=true) or Nginx sending Host + X-Forwarded-Proto: https
            // without X-Forwarded-Host, honor any explicit port on Host, otherwise use the scheme's default port.
            String rawHost = first(request.getHeader("Host"));
            if (rawHost != null) {
                int colon = rawHost.lastIndexOf(':');
                boolean hasPort = colon > 0 && rawHost.indexOf(']') < colon;
                port = hasPort ? parsePort(rawHost.substring(colon + 1), scheme) : defaultPort(scheme);
            } else {
                port = defaultPort(scheme);
            }
        }
        chain.doFilter(new PublicOriginRequest(request, scheme, hostName, port), response);
    }

    private static String first(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        int comma = header.indexOf(',');
        return (comma < 0 ? header : header.substring(0, comma)).trim();
    }

    private static int parsePort(String text, String scheme) {
        try {
            int port = Integer.parseInt(text);
            return port > 0 && port < 65536 ? port : defaultPort(scheme);
        } catch (NumberFormatException e) {
            return defaultPort(scheme);
        }
    }

    private static int defaultPort(String scheme) {
        return "https".equals(scheme) ? 443 : 80;
    }

    private static final class PublicOriginRequest extends HttpServletRequestWrapper {

        private final String scheme;
        private final String host;
        private final int port;

        PublicOriginRequest(HttpServletRequest request, String scheme, String host, int port) {
            super(request);
            this.scheme = scheme;
            this.host = host;
            this.port = port;
        }

        @Override
        public String getScheme() {
            return scheme;
        }

        @Override
        public boolean isSecure() {
            return "https".equals(scheme);
        }

        @Override
        public String getServerName() {
            return host;
        }

        @Override
        public int getServerPort() {
            return port;
        }

        @Override
        public StringBuffer getRequestURL() {
            StringBuffer url = new StringBuffer(scheme).append("://").append(host);
            if (port != defaultPort(scheme)) {
                url.append(':').append(port);
            }
            return url.append(getRequestURI());
        }
    }
}
