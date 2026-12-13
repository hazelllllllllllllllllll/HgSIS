package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;

/**
 * The address of the client behind a request, for rate limits and the email-code table.
 *
 * <p>{@code X-Forwarded-For} is believed only when the TCP peer is a trusted proxy, and then only as far as the
 * chain stays inside trusted proxies: the rightmost entry that is not one is the client. All {@code X-Forwarded-For}
 * header lines are flattened in arrival order so a forged leading header cannot bypass IP rate limits.
 */
public final class ClientAddress {

    private ClientAddress() {}

    public static String of(HttpServletRequest request, TrustedProxyMatcher trustedProxies) {
        String peer = request.getRemoteAddr();
        if (!trustedProxies.isTrusted(peer)) {
            return peer;
        }
        Enumeration<String> headers = request.getHeaders("X-Forwarded-For");
        if (headers == null || !headers.hasMoreElements()) {
            return peer;
        }
        List<String> hops = new ArrayList<>();
        while (headers.hasMoreElements()) {
            String value = headers.nextElement();
            if (value == null || value.isBlank()) {
                continue;
            }
            for (String part : value.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    hops.add(trimmed);
                }
            }
        }
        for (int i = hops.size() - 1; i >= 0; i--) {
            String hop = hops.get(i);
            if (!trustedProxies.isTrusted(hop)) {
                return hop.length() > 45 ? hop.substring(0, 45) : hop;
            }
        }
        return peer;
    }
}
