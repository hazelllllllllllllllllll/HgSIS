package org.hydrogen.webhooks.delivery;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;

/** A URL that passed egress validation, with the addresses it resolved to at that moment. */
public record ValidatedTarget(URI uri, String host, int port, List<InetAddress> addresses) {
    public ValidatedTarget {
        addresses = List.copyOf(addresses);
    }
}
