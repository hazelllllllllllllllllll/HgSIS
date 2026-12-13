package org.hydrogen.webhooks.delivery;

import java.net.InetAddress;
import java.util.List;

/**
 * Classifies a resolved address from its raw bytes with explicit CIDR tables. The JDK's {@code isSiteLocalAddress()}
 * family is deliberately not used: it misses CGNAT, {@code 0.0.0.0/8}, {@code 240.0.0.0/4}, the documentation and
 * benchmarking ranges and {@code fc00::/7}. IPv6 addresses that embed an IPv4 address are unwrapped and classified
 * by the embedded address.
 */
final class IpClassifier {

    enum Category { PUBLIC, LOOPBACK, BLOCKED }

    private record Cidr(long network, long mask) {
        static Cidr of(String spec) {
            String[] parts = spec.split("/");
            String[] octets = parts[0].split("\\.");
            long ip = 0;
            for (String octet : octets) {
                ip = (ip << 8) | Integer.parseInt(octet);
            }
            int bits = Integer.parseInt(parts[1]);
            long mask = bits == 0 ? 0 : (0xFFFFFFFFL << (32 - bits)) & 0xFFFFFFFFL;
            return new Cidr(ip & mask, mask);
        }

        boolean contains(long ip) {
            return (ip & mask) == network;
        }
    }

    private static final Cidr LOOPBACK_V4 = Cidr.of("127.0.0.0/8");

    private static final List<Cidr> BLOCKED_V4 = List.of(
            Cidr.of("0.0.0.0/8"),        // "this network", includes 0.0.0.0
            Cidr.of("10.0.0.0/8"),       // RFC 1918
            Cidr.of("100.64.0.0/10"),    // CGNAT, RFC 6598
            Cidr.of("169.254.0.0/16"),   // link-local, cloud metadata
            Cidr.of("172.16.0.0/12"),    // RFC 1918
            Cidr.of("192.0.0.0/24"),     // IETF protocol assignments
            Cidr.of("192.0.2.0/24"),     // TEST-NET-1
            Cidr.of("192.88.99.0/24"),   // 6to4 relay anycast
            Cidr.of("192.168.0.0/16"),   // RFC 1918
            Cidr.of("198.18.0.0/15"),    // benchmarking
            Cidr.of("198.51.100.0/24"),  // TEST-NET-2
            Cidr.of("203.0.113.0/24"),   // TEST-NET-3
            Cidr.of("224.0.0.0/4"),      // multicast
            Cidr.of("240.0.0.0/4"));     // reserved, includes 255.255.255.255

    private IpClassifier() {}

    static Category classify(InetAddress address) {
        byte[] b = address.getAddress();
        if (b.length == 4) {
            return classifyV4(b, 0);
        }
        if (b.length == 16) {
            return classifyV6(b);
        }
        return Category.BLOCKED;
    }

    private static Category classifyV4(byte[] b, int offset) {
        long ip = ((b[offset] & 0xFFL) << 24) | ((b[offset + 1] & 0xFFL) << 16)
                | ((b[offset + 2] & 0xFFL) << 8) | (b[offset + 3] & 0xFFL);
        if (LOOPBACK_V4.contains(ip)) {
            return Category.LOOPBACK;
        }
        for (Cidr blocked : BLOCKED_V4) {
            if (blocked.contains(ip)) {
                return Category.BLOCKED;
            }
        }
        return Category.PUBLIC;
    }

    private static Category classifyV6(byte[] b) {
        // ::ffff:a.b.c.d (IPv4-mapped): classify the embedded IPv4 address.
        if (allZero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
            return classifyV4(b, 12);
        }
        // :: and ::1
        if (allZero(b, 0, 15)) {
            return b[15] == 1 ? Category.LOOPBACK : Category.BLOCKED;
        }
        // ::/96 IPv4-compatible (deprecated): never a legitimate public target.
        if (allZero(b, 0, 12)) {
            return Category.BLOCKED;
        }
        // 64:ff9b::/96 NAT64 well-known prefix: classify the embedded IPv4 address.
        if (b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B && allZero(b, 4, 12)) {
            return classifyV4(b, 12);
        }
        // Everything outside global unicast 2000::/3 is blocked: ULA fc00::/7, link-local fe80::/10,
        // site-local fec0::/10, multicast ff00::/8, 100::/64 discard, other NAT64 prefixes, and so on.
        if ((b[0] & 0xE0) != 0x20) {
            return Category.BLOCKED;
        }
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b2 = b[2] & 0xFF;
        int b3 = b[3] & 0xFF;
        if (b0 == 0x20 && b1 == 0x01 && (b2 & 0xFE) == 0x00) {
            return Category.BLOCKED; // 2001::/23 IETF protocol assignments, incl. Teredo 2001::/32
        }
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) {
            return Category.BLOCKED; // 2001:db8::/32 documentation
        }
        if (b0 == 0x20 && b1 == 0x02) {
            return Category.BLOCKED; // 2002::/16 6to4
        }
        if (b0 == 0x3F && b1 == 0xFF && (b2 & 0xF0) == 0x00) {
            return Category.BLOCKED; // 3fff::/20 documentation
        }
        return Category.PUBLIC;
    }

    private static boolean allZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
