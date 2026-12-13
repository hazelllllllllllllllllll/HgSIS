package org.hydrogen.web.tenancy;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Decides whether a TCP peer address belongs to a reverse proxy we trust to set {@code X-Forwarded-Host}.
 *
 * <p>Configured from {@code hydrogen.proxy.trusted-cidrs}: each entry is a literal IPv4 or IPv6 address
 * (an exact match) or a CIDR block such as {@code 10.1.0.0/16}. An empty list trusts nobody. Only
 * literals are accepted, never host names, so neither configuration nor a request can trigger a DNS
 * lookup. A malformed entry fails at construction, so a typo cannot quietly widen or narrow the list.
 */
public final class TrustedProxyMatcher {

    private static final Pattern IPV4_LITERAL = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern IPV6_LITERAL = Pattern.compile("[0-9a-fA-F:.]+(%[\\w.-]+)?");

    private final List<Cidr> blocks;

    public TrustedProxyMatcher(List<String> cidrs) {
        this.blocks = cidrs == null
                ? List.of()
                : cidrs.stream().filter(c -> c != null && !c.isBlank()).map(c -> Cidr.parse(c.trim())).toList();
    }

    /** @param remoteAddr {@code request.getRemoteAddr()}; null, blank or non-IP text is never trusted */
    public boolean isTrusted(String remoteAddr) {
        if (blocks.isEmpty() || remoteAddr == null) {
            return false;
        }
        byte[] address = parseLiteral(remoteAddr.trim());
        if (address == null) {
            return false;
        }
        for (Cidr block : blocks) {
            if (block.contains(address)) {
                return true;
            }
        }
        return false;
    }

    /** Address bytes for an IP literal (4 or 16 of them), or null when the text is not one. Never queries DNS. */
    private static byte[] parseLiteral(String text) {
        boolean v4 = IPV4_LITERAL.matcher(text).matches();
        boolean v6 = text.indexOf(':') >= 0 && IPV6_LITERAL.matcher(text).matches();
        if (!v4 && !v6) {
            return null;
        }
        int zone = text.indexOf('%');
        String address = zone < 0 ? text : text.substring(0, zone); // a zone naming an unknown interface throws
        try {
            // A literal never reaches a resolver. An IPv4-mapped IPv6 address comes back as 4 bytes.
            return InetAddress.getByName(address).getAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private record Cidr(byte[] network, int prefixBits) {

        static Cidr parse(String entry) {
            int slash = entry.indexOf('/');
            String addressText = slash < 0 ? entry : entry.substring(0, slash);
            byte[] network = parseLiteral(addressText);
            if (network == null) {
                throw new IllegalArgumentException(
                        "hydrogen.proxy.trusted-cidrs entry '" + entry + "' is not an IPv4/IPv6 address or CIDR block");
            }
            int maxBits = network.length * 8;
            int prefix = maxBits;
            if (slash >= 0) {
                try {
                    prefix = Integer.parseInt(entry.substring(slash + 1));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(
                            "hydrogen.proxy.trusted-cidrs entry '" + entry + "' has a non-numeric prefix length", e);
                }
                if (prefix < 0 || prefix > maxBits) {
                    throw new IllegalArgumentException("hydrogen.proxy.trusted-cidrs entry '" + entry
                            + "' has a prefix length outside 0-" + maxBits);
                }
            }
            return new Cidr(network, prefix);
        }

        boolean contains(byte[] address) {
            if (address.length != network.length) {
                return false; // IPv4 rules never match IPv6 peers, and the reverse
            }
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (address[i] != network[i]) {
                    return false;
                }
            }
            int remainder = prefixBits % 8;
            if (remainder == 0) {
                return true;
            }
            int mask = 0xFF << (8 - remainder) & 0xFF;
            return (address[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }
}
