package org.hydrogen.webhooks.delivery;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.StandardConstants;
import javax.net.ssl.TrustManagerFactory;

/** Loopback servers for the pinned-client tests: a TLS one with a throwaway certificate and a raw-bytes one. */
final class TestServers {

    static final String PASSWORD = "changeit";

    private TestServers() {}

    /** Writes the response for one request. {@code request} is the raw head and body the client sent. */
    @FunctionalInterface
    interface Responder {
        void respond(String request, OutputStream out) throws IOException, InterruptedException;
    }

    /**
     * A self-signed certificate generated now with the JDK's own {@code keytool} (so the test needs nothing outside
     * the JDK and never rots), valid for {@code sans} such as {@code dns:hooks.pinning.test,ip:93.184.216.34}.
     */
    static KeyStore selfSignedKeyStore(Path dir, String commonName, String sans) throws Exception {
        Path file = dir.resolve(commonName + ".p12");
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", windows ? "keytool.exe" : "keytool");
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "server",
                "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=" + commonName, "-ext", "san=" + sans,
                "-validity", "2", "-storetype", "PKCS12", "-keystore", file.toString(),
                "-storepass", PASSWORD, "-keypass", PASSWORD)
                .redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new IllegalStateException("keytool failed: " + new String(output, StandardCharsets.UTF_8));
        }
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            store.load(in, PASSWORD.toCharArray());
        }
        return store;
    }

    static SSLContext serverContext(KeyStore store) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance("PKIX");
        kmf.init(store, PASSWORD.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        return context;
    }

    /** A client context that trusts exactly the given self-signed certificate and nothing else. */
    static SSLContext clientTrusting(KeyStore store) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
        tmf.init(store);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context;
    }

    /** Reads one request head plus a {@code Content-Length} body. */
    static String readRequest(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int b = in.read();
            if (b < 0) {
                return head.toString(StandardCharsets.ISO_8859_1);
            }
            head.write(b);
            state = (b == '\r' && (state == 0 || state == 2)) || (b == '\n' && (state == 1 || state == 3))
                    ? state + 1 : (b == '\r' ? 1 : 0);
        }
        String text = head.toString(StandardCharsets.ISO_8859_1);
        int length = 0;
        for (String line : text.split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                length = Integer.parseInt(line.substring(15).trim());
            }
        }
        return text + new String(in.readNBytes(length), StandardCharsets.UTF_8);
    }

    /** Plain TCP server answering every connection with a scripted {@link Responder}. */
    static final class RawServer implements AutoCloseable {
        final ServerSocket socket;
        final List<String> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger accepted = new AtomicInteger();
        final AtomicInteger closedByClient = new AtomicInteger();
        private volatile Responder responder;

        RawServer(Responder responder) throws IOException {
            this.responder = responder;
            this.socket = new ServerSocket(0, 512, InetAddress.getLoopbackAddress());
            Thread.ofPlatform().daemon().name("raw-test-server").start(this::acceptLoop);
        }

        int port() {
            return socket.getLocalPort();
        }

        void respondWith(Responder next) {
            this.responder = next;
        }

        private void acceptLoop() {
            while (!socket.isClosed()) {
                try {
                    Socket s = socket.accept();
                    accepted.incrementAndGet();
                    Thread.ofPlatform().daemon().start(() -> handle(s));
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void handle(Socket s) {
            try (s) {
                InputStream in = s.getInputStream();
                String request = readRequest(in);
                requests.add(request);
                responder.respond(request, s.getOutputStream());
                s.getOutputStream().flush();
                s.shutdownOutput();
                // Wait for the client to hang up, so tests can count connections the client closed.
                while (in.read() >= 0) {
                    // drain
                }
                closedByClient.incrementAndGet();
            } catch (IOException e) {
                closedByClient.incrementAndGet();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    /** TLS server presenting one certificate; records the SNI names and requests it saw. */
    static final class TlsServer implements AutoCloseable {
        final SSLServerSocket socket;
        final List<SNIServerName> serverNames = new CopyOnWriteArrayList<>();
        final AtomicInteger handshakes = new AtomicInteger();
        final List<String> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger handshakeFailures = new AtomicInteger();

        TlsServer(SSLContext context) throws IOException {
            this.socket = (SSLServerSocket) context.getServerSocketFactory()
                    .createServerSocket(0, 50, InetAddress.getLoopbackAddress());
            // Record every SNI name offered, even when the client later refuses the certificate.
            SSLParameters params = socket.getSSLParameters();
            params.setSNIMatchers(List.of(new SNIMatcher(StandardConstants.SNI_HOST_NAME) {
                @Override
                public boolean matches(SNIServerName serverName) {
                    serverNames.add(serverName);
                    return true;
                }
            }));
            socket.setSSLParameters(params);
            Thread.ofPlatform().daemon().name("tls-test-server").start(this::acceptLoop);
        }

        int port() {
            return socket.getLocalPort();
        }

        List<String> sniHostNames() {
            return serverNames.stream().map(name -> new SNIHostName(name.getEncoded()).getAsciiName()).toList();
        }

        private void acceptLoop() {
            while (!socket.isClosed()) {
                try {
                    SSLSocket s = (SSLSocket) socket.accept();
                    Thread.ofPlatform().daemon().start(() -> handle(s));
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void handle(SSLSocket s) {
            try (s) {
                s.setSoTimeout(5000);
                handshakes.incrementAndGet();
                try {
                    s.startHandshake();
                } catch (IOException e) {
                    handshakeFailures.incrementAndGet();
                    return;
                }
                String request = readRequest(s.getInputStream());
                if (request.isEmpty()) {
                    return;
                }
                requests.add(request);
                s.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
            } catch (IOException ignored) {
                // the client may hang up first
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
