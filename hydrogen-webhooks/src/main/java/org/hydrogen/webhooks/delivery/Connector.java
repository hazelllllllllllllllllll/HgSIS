package org.hydrogen.webhooks.delivery;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;

/**
 * Opens the TCP connection to one vetted address. Package-private: production always uses {@link #direct()}; tests
 * substitute a recording connector to prove which address the dispatcher dialled.
 */
@FunctionalInterface
interface Connector {

    /**
     * @param address an already-resolved address (never a hostname: callers build it from an {@code InetAddress})
     */
    Socket connect(InetSocketAddress address, int timeoutMillis) throws IOException;

    /** A plain socket that ignores any system SOCKS or HTTP proxy settings. */
    static Connector direct() {
        return (address, timeoutMillis) -> {
            if (address.isUnresolved()) {
                throw new IOException("refusing to connect to an unresolved address");
            }
            Socket socket = new Socket(Proxy.NO_PROXY);
            try {
                socket.connect(address, timeoutMillis);
                return socket;
            } catch (IOException | RuntimeException e) {
                socket.close();
                throw e;
            }
        };
    }
}
