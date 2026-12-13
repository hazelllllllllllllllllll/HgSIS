package org.hydrogen.webhooks.delivery;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;

/**
 * A URL that passed egress validation, with the addresses it resolved to at that moment. {@code toString()} redacts
 * the URL, host and addresses (the URL may carry tokens), as {@link OutboundWebhook} does.
 */
public record ValidatedTarget(URI uri, String host, int port, List<InetAddress> addresses) {
    public ValidatedTarget {
        addresses = List.copyOf(addresses);
    }

    @Override
    public String toString() {
        return "ValidatedTarget[uri=<redacted>, host=<redacted>, port=" + port + ", addresses=" + addresses.size() + "]";
    }
}
