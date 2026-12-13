package org.hydrogen.web.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class TrustedProxyMatcherTest {

    @Test
    void emptyListTrustsNobody() {
        assertThat(new TrustedProxyMatcher(List.of()).isTrusted("127.0.0.1")).isFalse();
    }

    @Test
    void exactIpv4MatchesOnlyThatAddress() {
        TrustedProxyMatcher m = new TrustedProxyMatcher(List.of("10.0.0.5"));
        assertThat(m.isTrusted("10.0.0.5")).isTrue();
        assertThat(m.isTrusted("10.0.0.6")).isFalse();
    }

    @Test
    void ipv4CidrMatchesRange() {
        TrustedProxyMatcher m = new TrustedProxyMatcher(List.of("10.1.0.0/16", "127.0.0.1/32"));
        assertThat(m.isTrusted("10.1.200.9")).isTrue();
        assertThat(m.isTrusted("10.2.0.1")).isFalse();
        assertThat(m.isTrusted("127.0.0.1")).isTrue();
        assertThat(m.isTrusted("127.0.0.2")).isFalse();
    }

    @Test
    void nonByteAlignedPrefixWorks() {
        TrustedProxyMatcher m = new TrustedProxyMatcher(List.of("192.168.1.128/25"));
        assertThat(m.isTrusted("192.168.1.200")).isTrue();
        assertThat(m.isTrusted("192.168.1.127")).isFalse();
    }

    @Test
    void zeroPrefixTrustsEveryAddressOfThatFamilyOnly() {
        TrustedProxyMatcher m = new TrustedProxyMatcher(List.of("0.0.0.0/0"));
        assertThat(m.isTrusted("203.0.113.9")).isTrue();
        assertThat(m.isTrusted("2001:db8::1")).isFalse();
    }

    @Test
    void ipv6CidrAndLoopback() {
        TrustedProxyMatcher m = new TrustedProxyMatcher(List.of("::1/128", "fd00::/8"));
        assertThat(m.isTrusted("::1")).isTrue();
        assertThat(m.isTrusted("0:0:0:0:0:0:0:1")).isTrue();
        assertThat(m.isTrusted("fd12:3456::1")).isTrue();
        assertThat(m.isTrusted("fe80::1")).isFalse();
    }

    @Test
    void ipv4MappedIpv6RemoteAddrMatchesIpv4Rule() {
        TrustedProxyMatcher m = new TrustedProxyMatcher(List.of("127.0.0.1/32"));
        assertThat(m.isTrusted("::ffff:127.0.0.1")).isTrue();
    }

    @Test
    void zoneIdOnRemoteAddrIsIgnored() {
        assertThat(new TrustedProxyMatcher(List.of("fe80::/10")).isTrusted("fe80::1%eth0")).isTrue();
    }

    @Test
    void garbageOrNullRemoteAddrIsNotTrustedAndNeverResolvesDns() {
        TrustedProxyMatcher m = new TrustedProxyMatcher(List.of("0.0.0.0/0"));
        assertThat(m.isTrusted(null)).isFalse();
        assertThat(m.isTrusted("")).isFalse();
        assertThat(m.isTrusted("localhost")).isFalse();
        assertThat(m.isTrusted("not an ip")).isFalse();
    }

    @Test
    void blankEntriesAreSkippedAndMalformedOnesFailFast() {
        assertThat(new TrustedProxyMatcher(List.of(" ", "10.0.0.1")).isTrusted("10.0.0.1")).isTrue();
        assertThatThrownBy(() -> new TrustedProxyMatcher(List.of("proxy.internal"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TrustedProxyMatcher(List.of("10.0.0.0/33"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TrustedProxyMatcher(List.of("10.0.0.0/x"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TrustedProxyMatcher(List.of("::1/129"))).isInstanceOf(IllegalArgumentException.class);
    }
}
