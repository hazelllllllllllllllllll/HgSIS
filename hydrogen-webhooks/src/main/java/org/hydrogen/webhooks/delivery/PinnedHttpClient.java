package org.hydrogen.webhooks.delivery;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Sends one request over a connection pinned to an address {@link WebhookUrlGuard} already vetted. It never resolves
 * a hostname: the TCP connection is opened to an {@code InetSocketAddress} built from a vetted {@code InetAddress},
 * and TLS is layered over that socket with the original hostname used only for SNI and certificate verification.
 *
 * <p>Vetted addresses are tried in order, moving on only when the TCP connect itself fails. A watchdog closes the
 * socket at the hard deadline, so a slow handshake or a trickled body cannot outlive it; per-read socket timeouts
 * bound the time to response headers.
 */
final class PinnedHttpClient implements AutoCloseable {

    static final List<String> TLS_PROTOCOLS = List.of("TLSv1.3", "TLSv1.2");

    private final SSLSocketFactory tlsFactory;
    private final Connector connector;
    private final ScheduledThreadPoolExecutor watchdog;

    PinnedHttpClient(SSLSocketFactory tlsFactory, Connector connector) {
        this.tlsFactory = tlsFactory;
        this.connector = connector;
        this.watchdog = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "hydrogen-webhook-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        this.watchdog.setRemoveOnCancelPolicy(true);
    }

    /**
     * @param request        the complete request bytes from {@link Http11Exchange#requestBytes}
     * @param deadlineNanos  {@link System#nanoTime()} value at which everything must be over
     */
    Http11Exchange.Response execute(ValidatedTarget target, boolean tls, byte[] request, Duration connectTimeout,
                                    Duration requestTimeout, int maxBodyBytes, long deadlineNanos)
            throws DeliveryFailure {
        long delay = deadlineNanos - System.nanoTime();
        if (delay <= 0) {
            throw new DeliveryFailure(DeliveryAttemptResult.ErrorCode.TIMEOUT);
        }
        AtomicBoolean fired = new AtomicBoolean();
        AtomicReference<Socket> current = new AtomicReference<>();
        ScheduledFuture<?> alarm = watchdog.schedule(() -> {
            fired.set(true);
            closeQuietly(current.get());
        }, delay, TimeUnit.NANOSECONDS);
        Socket raw = null;
        Socket io = null;
        try {
            raw = connect(target, connectTimeout, deadlineNanos);
            current.set(raw);
            if (fired.get()) {
                throw new DeliveryFailure(DeliveryAttemptResult.ErrorCode.TIMEOUT);
            }
            io = tls ? handshake(raw, target, deadlineNanos) : raw;
            OutputStream out = io.getOutputStream();
            out.write(request);
            out.flush();
            long headerDeadline = Math.min(System.nanoTime() + requestTimeout.toNanos(), deadlineNanos);
            Socket reading = io;
            return Http11Exchange.readResponse(io.getInputStream(), maxBodyBytes, headerPhase -> {
                long until = headerPhase ? headerDeadline : deadlineNanos;
                long remaining = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime());
                if (remaining <= 0) {
                    throw new SocketTimeoutException();
                }
                reading.setSoTimeout((int) Math.min(remaining, Integer.MAX_VALUE));
            });
        } catch (SocketTimeoutException e) {
            throw new DeliveryFailure(DeliveryAttemptResult.ErrorCode.TIMEOUT);
        } catch (SSLException e) {
            throw new DeliveryFailure(timedOut(fired, deadlineNanos)
                    ? DeliveryAttemptResult.ErrorCode.TIMEOUT : DeliveryAttemptResult.ErrorCode.TLS_FAILURE);
        } catch (IOException | RuntimeException e) {
            throw new DeliveryFailure(timedOut(fired, deadlineNanos)
                    ? DeliveryAttemptResult.ErrorCode.TIMEOUT : DeliveryAttemptResult.ErrorCode.NETWORK_ERROR);
        } finally {
            alarm.cancel(false);
            closeQuietly(raw); // the raw socket first: closing it never blocks behind a TLS reader
            if (io != raw) {
                closeQuietly(io);
            }
        }
    }

    private Socket connect(ValidatedTarget target, Duration connectTimeout, long deadlineNanos) throws DeliveryFailure {
        for (InetAddress address : target.addresses()) {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remaining <= 0) {
                throw new DeliveryFailure(DeliveryAttemptResult.ErrorCode.TIMEOUT);
            }
            int timeout = (int) Math.max(1, Math.min(connectTimeout.toMillis(), remaining));
            try {
                return connector.connect(new InetSocketAddress(address, target.port()), timeout);
            } catch (IOException e) {
                // Nothing was written yet, so the next vetted address is safe to try.
            }
        }
        throw new DeliveryFailure(deadlineNanos - System.nanoTime() <= 0
                ? DeliveryAttemptResult.ErrorCode.TIMEOUT : DeliveryAttemptResult.ErrorCode.CONNECT_FAILED);
    }

    private SSLSocket handshake(Socket raw, ValidatedTarget target, long deadlineNanos) throws IOException {
        String host = tlsHost(target.host());
        SSLSocket socket = (SSLSocket) tlsFactory.createSocket(raw, host, target.port(), true);
        socket.setSSLParameters(tlsParameters(socket.getSSLParameters(), host));
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (remaining <= 0) {
            throw new SocketTimeoutException();
        }
        socket.setSoTimeout((int) Math.min(remaining, Integer.MAX_VALUE));
        socket.startHandshake();
        return socket;
    }

    /**
     * HTTPS endpoint identification against {@code host}, SNI for DNS names only (RFC 6066 forbids IP literals),
     * and TLS 1.2 or later.
     */
    static SSLParameters tlsParameters(SSLParameters base, String host) throws SSLException {
        base.setEndpointIdentificationAlgorithm("HTTPS");
        List<SNIServerName> serverNames = isIpLiteral(host) ? List.of() : List.of(new SNIHostName(host));
        base.setServerNames(serverNames);
        List<String> protocols = new ArrayList<>();
        for (String protocol : base.getProtocols()) {
            if (TLS_PROTOCOLS.contains(protocol)) {
                protocols.add(protocol);
            }
        }
        if (protocols.isEmpty()) {
            throw new SSLException("no TLS 1.2+ protocol enabled");
        }
        base.setProtocols(protocols.toArray(String[]::new));
        return base;
    }

    /** The URL host as TLS needs it: IPv6 brackets removed. */
    static String tlsHost(String urlHost) {
        return urlHost.startsWith("[") && urlHost.endsWith("]") ? urlHost.substring(1, urlHost.length() - 1) : urlHost;
    }

    static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) {
                return false;
            }
        }
        return !host.isEmpty();
    }

    private static boolean timedOut(AtomicBoolean fired, long deadlineNanos) {
        return fired.get() || deadlineNanos - System.nanoTime() <= 0;
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing is best effort
            }
        }
    }

    @Override
    public void close() {
        watchdog.shutdownNow();
    }
}
