package org.hydrogen.webhooks.delivery;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** Resolves a hostname to ALL of its A/AAAA addresses. Injectable so SSRF tests never touch real DNS. */
@FunctionalInterface
public interface DnsResolver {

    InetAddress[] resolve(String host) throws UnknownHostException;

    /** The JVM resolver ({@link InetAddress#getAllByName}). */
    static DnsResolver system() {
        return InetAddress::getAllByName;
    }
}
