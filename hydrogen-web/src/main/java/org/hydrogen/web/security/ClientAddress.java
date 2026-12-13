package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;

/**
 * The address of the client behind a request, for rate limits and the email-code table.
 *
 * <p>{@code X-Forwarded-For} is believed only when the TCP peer is a trusted proxy, and then only as far as the
 * chain stays inside trusted proxies: the rightmost entry that is not one is the client. Anyone else's header is
 * ignored, so a client cannot pick an address to dodge a per-address limit.
 */
public final class ClientAddress {

    private ClientAddress() {}

    public static String of(HttpServletRequest request, TrustedProxyMatcher trustedProxies) {
        String peer = request.getRemoteAddr();
        if (!trustedProxies.isTrusted(peer)) {
            return peer;
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded == null || forwarded.isBlank()) {
            return peer;
        }
        String[] hops = forwarded.split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = hops[i].trim();
            if (!hop.isEmpty() && !trustedProxies.isTrusted(hop)) {
                return hop.length() > 45 ? hop.substring(0, 45) : hop;
            }
        }
        return peer;
    }
}
