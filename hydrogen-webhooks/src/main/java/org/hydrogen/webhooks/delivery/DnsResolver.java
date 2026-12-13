package org.hydrogen.webhooks.delivery;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Resolves a hostname to ALL of its A/AAAA addresses. Injectable so SSRF tests never touch real DNS.
 *
 * <p><b>Production uses {@link #system()}.</b> The dispatcher connects only to the addresses this resolver returned
 * to {@link WebhookUrlGuard} and never resolves the name again, so whatever this returns is what gets dialled. A
 * custom resolver is therefore part of the SSRF boundary: it must return every A/AAAA answer, never a filtered or
 * rewritten subset.
 */
@FunctionalInterface
public interface DnsResolver {

    InetAddress[] resolve(String host) throws UnknownHostException;

    /** The JVM resolver ({@link InetAddress#getAllByName}). */
    static DnsResolver system() {
        return InetAddress::getAllByName;
    }
}
