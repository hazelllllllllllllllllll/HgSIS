package org.hydrogen.feeds.wayne;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.client.session.ClientSession.ClientSessionEvent;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.sftp.SftpModuleProperties;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.hydrogen.spi.transportation.TransportationSyncTransportProvider;

/**
 * Pure-JVM host-key-pinned SFTP transport provider for Wayne RESA feeds and routing syncs.
 *
 * <p>Enforces DNS-resolved SSRF egress filtering (rejecting loopback, link-local, RFC 1918, CGNAT,
 * multicast, and non-global IPv6 addresses before dialing) and mandatory constant-time {@code SHA256:}
 * SSH host-key verification before transmitting any credentials.
 */
public final class PinnedSftpFeedTransport implements TransportationSyncTransportProvider {

    public static final String PROVIDER_ID = "wayne-pinned-sftp";

    public static final String KEY_HOST = "host";
    public static final String KEY_PORT = "port";
    public static final String KEY_USERNAME = "username";
    public static final String KEY_PASSWORD = "password";
    public static final String KEY_PRIVATE_KEY_PEM = "privateKeyPem";
    public static final String KEY_HOST_KEY_FINGERPRINT = "hostKeyFingerprint";
    public static final String KEY_OUTBOUND_PATH = "outboundPath";
    public static final String KEY_INBOUND_PATH = "inboundPath";

    public static final int DEFAULT_SFTP_PORT = 22;
    public static final int MAX_DOWNLOAD_BYTES = 20 * 1024 * 1024;
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_AUTH_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_SFTP_CHANNEL_TIMEOUT = Duration.ofSeconds(15);

    private static final int IO_BUFFER_SIZE = 16_384;
    private static final int SFTP_V5 = 5;
    private static final int MAX_HOST_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;
    private static final Pattern SHA256_FINGERPRINT_PATTERN = Pattern.compile("^SHA256:[A-Za-z0-9+/=_-]{8,128}$");
    private static final Pattern CANONICAL_IPV4 = Pattern.compile(
            "(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)");
    private static final Pattern NUMERIC_LABEL = Pattern.compile("\\d+|0[xX][0-9a-fA-F]*");

    /** Pluggable DNS resolution seam for SSRF egress validation and deterministic tests. */
    @FunctionalInterface
    public interface DnsResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final boolean allowLoopbackForTest;
    private final DnsResolver dnsResolver;
    private final Clock clock;
    private final Duration connectTimeout;
    private final Duration authTimeout;
    private final Duration sftpChannelTimeout;

    public PinnedSftpFeedTransport() {
        this(
                false,
                InetAddress::getAllByName,
                Clock.systemUTC(),
                DEFAULT_CONNECT_TIMEOUT,
                DEFAULT_AUTH_TIMEOUT,
                DEFAULT_SFTP_CHANNEL_TIMEOUT);
    }

    public PinnedSftpFeedTransport(boolean allowLoopbackForTest, DnsResolver dnsResolver, Clock clock) {
        this(
                allowLoopbackForTest,
                dnsResolver,
                clock,
                DEFAULT_CONNECT_TIMEOUT,
                DEFAULT_AUTH_TIMEOUT,
                DEFAULT_SFTP_CHANNEL_TIMEOUT);
    }

    public PinnedSftpFeedTransport(
            boolean allowLoopbackForTest,
            DnsResolver dnsResolver,
            Clock clock,
            Duration connectTimeout,
            Duration authTimeout,
            Duration sftpChannelTimeout) {
        this.allowLoopbackForTest = allowLoopbackForTest;
        this.dnsResolver = dnsResolver != null ? dnsResolver : InetAddress::getAllByName;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.connectTimeout = requirePositive(connectTimeout, "connectTimeout");
        this.authTimeout = requirePositive(authTimeout, "authTimeout");
        this.sftpChannelTimeout = requirePositive(sftpChannelTimeout, "sftpChannelTimeout");
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    @Override
    public ConnectionCheckResult testConnection(Map<String, String> decryptedSettings) {
        try {
            ParsedSettings settings = parseSettings(decryptedSettings);
            InetAddress validatedAddress = validateEgressHost(settings.host()).getFirst();
            withVerifiedSftp(validatedAddress, settings, sftp -> {
                boolean checked = false;
                if (!settings.outboundPath().isEmpty()) {
                    verifyRemoteDirectory(sftp, sanitizeRemotePath(settings.outboundPath()));
                    checked = true;
                }
                if (!settings.inboundPath().isEmpty()) {
                    verifyRemoteDirectory(sftp, sanitizeRemotePath(settings.inboundPath()));
                    checked = true;
                }
                if (!checked) {
                    verifyRemoteDirectory(sftp, ".");
                }
                return null;
            });
            return new ConnectionCheckResult(
                    true,
                    "Connected to " + settings.host() + ":" + settings.port()
                            + " and verified pinned SHA256 SSH host key.",
                    clock.instant());
        } catch (IllegalArgumentException | SecurityException ex) {
            return new ConnectionCheckResult(false, ex.getMessage(), clock.instant());
        } catch (IOException ex) {
            return new ConnectionCheckResult(
                    false,
                    "SFTP connection failed (" + ex.getClass().getSimpleName() + "): " + ex.getMessage(),
                    clock.instant());
        }
    }

    @Override
    public TransportResult pushExport(Map<String, String> decryptedSettings, String fileName, byte[] csvContent) {
        Objects.requireNonNull(csvContent, "csvContent");
        String safeFileName = sanitizeFileName(fileName);
        ParsedSettings settings = parseSettings(decryptedSettings);
        InetAddress validatedAddress = validateEgressHost(settings.host()).getFirst();
        String outboundDir = settings.outboundPath().isEmpty() ? "." : sanitizeRemotePath(settings.outboundPath());
        String targetPath = joinRemoteDirAndFile(outboundDir, safeFileName);

        try {
            withVerifiedSftp(validatedAddress, settings, sftp -> {
                String tempPath = targetPath + ".tmp-" + UUID.randomUUID();
                boolean uploaded = false;
                try {
                    try (OutputStream out = sftp.write(
                            tempPath,
                            SftpClient.OpenMode.Write,
                            SftpClient.OpenMode.Create,
                            SftpClient.OpenMode.Truncate)) {
                        out.write(csvContent);
                        out.flush();
                    }
                    renameReplacing(sftp, tempPath, targetPath);
                    uploaded = true;
                    return null;
                } finally {
                    if (!uploaded) {
                        try {
                            sftp.remove(tempPath);
                        } catch (IOException ignoredCleanup) {
                            // Best-effort temp cleanup.
                        }
                    }
                }
            });
            return new TransportResult(
                    true,
                    targetPath,
                    "Uploaded " + csvContent.length + " byte(s) to " + targetPath + ".",
                    clock.instant());
        } catch (IOException ex) {
            throw new IllegalStateException(
                    "Pinned SFTP export upload failed for " + settings.host() + ":" + settings.port()
                            + ": " + ex.getMessage(),
                    ex);
        }
    }

    @Override
    public Optional<PulledFile> pullLatestAssignments(Map<String, String> decryptedSettings) {
        ParsedSettings settings = parseSettings(decryptedSettings);
        InetAddress validatedAddress = validateEgressHost(settings.host()).getFirst();
        String inboundDir = settings.inboundPath().isEmpty() ? "." : sanitizeRemotePath(settings.inboundPath());

        try {
            return withVerifiedSftp(validatedAddress, settings, sftp -> {
                List<RemoteCandidate> candidates = new ArrayList<>();
                for (SftpClient.DirEntry entry : sftp.readDir(inboundDir)) {
                    String name = entry.getFilename();
                    if (name == null || ".".equals(name) || "..".equals(name)) {
                        continue;
                    }
                    SftpClient.Attributes attrs = entry.getAttributes();
                    if (attrs == null || !attrs.isRegularFile() || !isSupportedFeedFileName(name)) {
                        continue;
                    }
                    FileTime mtime = attrs.getModifyTime();
                    long mtimeMillis = mtime != null ? mtime.toMillis() : 0L;
                    candidates.add(new RemoteCandidate(name, mtimeMillis, attrs.getSize()));
                }
                if (candidates.isEmpty()) {
                    return Optional.empty();
                }
                candidates.sort(Comparator.comparingLong(RemoteCandidate::modifyTimeMillis)
                        .reversed()
                        .thenComparing(RemoteCandidate::fileName, Comparator.reverseOrder()));

                RemoteCandidate latest = candidates.getFirst();
                if (latest.size() > MAX_DOWNLOAD_BYTES) {
                    throw new IOException("Remote SFTP feed exceeds maximum allowed size of "
                            + MAX_DOWNLOAD_BYTES + " bytes.");
                }
                String entryPath = joinRemoteDirAndFile(inboundDir, latest.fileName());
                byte[] bytes = readBoundedBytes(sftp, entryPath, MAX_DOWNLOAD_BYTES);
                return Optional.of(new PulledFile(latest.fileName(), bytes, clock.instant()));
            });
        } catch (IOException ex) {
            throw new IllegalStateException(
                    "Pinned SFTP pull failed for " + settings.host() + ":" + settings.port()
                            + ": " + ex.getMessage(),
                    ex);
        }
    }

    private <T> T withVerifiedSftp(
            InetAddress validatedAddress, ParsedSettings settings, SftpOperation<T> operation) throws IOException {
        boolean hasPrivateKey = !settings.privateKeyPem().isEmpty();
        boolean hasPassword = !settings.password().isEmpty();
        if (!hasPrivateKey && !hasPassword) {
            throw new IOException("SFTP authentication requires either an SSH private key or a password.");
        }

        String normalizedPinned = normalizeSha256Fingerprint(settings.hostKeyFingerprint());
        AtomicReference<String> verifiedPresented = new AtomicReference<>();
        AtomicReference<SecurityException> hostKeyFailure = new AtomicReference<>();

        ServerKeyVerifier pinningVerifier = (ClientSession session, SocketAddress remoteAddress, PublicKey serverKey) -> {
            if (serverKey == null) {
                hostKeyFailure.compareAndSet(null, new SecurityException(
                        "Remote SFTP server did not present an SSH host public key."));
                return false;
            }
            String presented = KeyUtils.getFingerPrint(BuiltinDigests.sha256, serverKey);
            if (presented == null || !SHA256_FINGERPRINT_PATTERN.matcher(presented.trim()).matches()) {
                hostKeyFailure.compareAndSet(null, new SecurityException(
                        "Remote SFTP server did not present a valid SHA256: SSH host key fingerprint."));
                return false;
            }
            byte[] expectedBytes = normalizedPinned.getBytes(StandardCharsets.UTF_8);
            byte[] presentedBytes = normalizeSha256Fingerprint(presented).getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(expectedBytes, presentedBytes)) {
                hostKeyFailure.compareAndSet(null, new SecurityException(
                        "Remote SFTP server host key fingerprint does not match the pinned SHA256: key."));
                return false;
            }
            verifiedPresented.set(presented.trim());
            return true;
        };

        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
            client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
            client.setServerKeyVerifier(pinningVerifier);
            SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(client, sftpChannelTimeout);
            client.start();

            try (ClientSession session = client
                    .connect(settings.username(), validatedAddress.getHostAddress(), settings.port())
                    .verify(connectTimeout)
                    .getSession()) {

                Set<ClientSessionEvent> state = session.waitFor(
                        EnumSet.of(ClientSessionEvent.WAIT_AUTH, ClientSessionEvent.CLOSED),
                        connectTimeout.toMillis());
                if (hostKeyFailure.get() != null) {
                    throw hostKeyFailure.get();
                }
                if (verifiedPresented.get() == null) {
                    throw new SecurityException(
                            "Remote SFTP server host key was not verified against the pinned SHA256: fingerprint.");
                }
                if (!state.contains(ClientSessionEvent.WAIT_AUTH) || state.contains(ClientSessionEvent.CLOSED)) {
                    throw new IOException("SSH session closed before authentication could begin.");
                }

                if (hasPrivateKey) {
                    for (KeyPair keyPair : loadInMemoryPrivateKey(settings.privateKeyPem(), settings.password())) {
                        session.addPublicKeyIdentity(keyPair);
                    }
                }
                if (hasPassword) {
                    session.addPasswordIdentity(settings.password());
                }

                session.auth().verify(authTimeout);
                if (hostKeyFailure.get() != null) {
                    throw hostKeyFailure.get();
                }

                try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session)) {
                    return operation.execute(sftp);
                }
            } catch (IOException ex) {
                if (hostKeyFailure.get() != null) {
                    throw hostKeyFailure.get();
                }
                throw ex;
            }
        }
    }

    private static List<KeyPair> loadInMemoryPrivateKey(String privateKeyPem, String passphrase) throws IOException {
        byte[] keyBytes = privateKeyPem.getBytes(StandardCharsets.UTF_8);
        FilePasswordProvider passwordProvider = !passphrase.isEmpty()
                ? FilePasswordProvider.of(passphrase)
                : null;
        try (ByteArrayInputStream in = new ByteArrayInputStream(keyBytes)) {
            Iterable<KeyPair> loaded = SecurityUtils.loadKeyPairIdentities(
                    null, () -> "wayne-sftp-private-key", in, passwordProvider);
            List<KeyPair> pairs = new ArrayList<>();
            if (loaded != null) {
                for (KeyPair kp : loaded) {
                    if (kp != null) {
                        pairs.add(kp);
                    }
                }
            }
            if (pairs.isEmpty()) {
                throw new IOException("Configured SFTP private key PEM did not contain a valid key pair.");
            }
            return pairs;
        } catch (GeneralSecurityException ex) {
            throw new IOException("Unable to parse configured SFTP private key PEM.", ex);
        } finally {
            Arrays.fill(keyBytes, (byte) 0);
        }
    }

    private static void verifyRemoteDirectory(SftpClient sftp, String remoteDir) throws IOException {
        SftpClient.Attributes attrs = sftp.stat(remoteDir);
        if (attrs == null || !attrs.isDirectory()) {
            throw new IOException("Configured SFTP path is not an accessible directory: " + remoteDir);
        }
    }

    private static void renameReplacing(SftpClient sftp, String tempPath, String targetPath) throws IOException {
        if (sftp.getVersion() >= SFTP_V5) {
            try {
                sftp.rename(tempPath, targetPath, SftpClient.CopyMode.Overwrite);
                return;
            } catch (UnsupportedOperationException | IOException ignored) {
                // Fall back to SFTP v3 rename sequence below.
            }
        }
        try {
            sftp.rename(tempPath, targetPath);
        } catch (IOException firstFailure) {
            try {
                sftp.remove(targetPath);
            } catch (IOException ignoredRemove) {
                // Retry rename to propagate the underlying failure if needed.
            }
            sftp.rename(tempPath, targetPath);
        }
    }

    private static byte[] readBoundedBytes(SftpClient sftp, String entryPath, int maxBytes) throws IOException {
        try (InputStream in = sftp.read(entryPath);
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[IO_BUFFER_SIZE];
            int total = 0;
            int read;
            while ((read = in.read(buf)) >= 0) {
                if (read == 0) {
                    continue;
                }
                total += read;
                if (total > maxBytes) {
                    throw new IOException("Remote SFTP feed exceeds maximum allowed size of "
                            + maxBytes + " bytes.");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    private ParsedSettings parseSettings(Map<String, String> settings) {
        if (settings == null || settings.isEmpty()) {
            throw new IllegalArgumentException("SFTP transport settings are required.");
        }
        String host = firstNonBlank(settings, KEY_HOST);
        if (host.isEmpty()) {
            throw new IllegalArgumentException("SFTP host is required.");
        }
        int port = DEFAULT_SFTP_PORT;
        String rawPort = firstNonBlank(settings, KEY_PORT);
        if (!rawPort.isEmpty()) {
            try {
                port = Integer.parseInt(rawPort);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("SFTP port must be a valid integer between 1 and 65535.", ex);
            }
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("SFTP port must be between 1 and 65535.");
        }
        String username = firstNonBlank(settings, KEY_USERNAME);
        if (username.isEmpty()) {
            throw new IllegalArgumentException("SFTP username is required.");
        }
        String fingerprint = firstNonBlank(settings, KEY_HOST_KEY_FINGERPRINT, "host_key_fingerprint");
        if (!SHA256_FINGERPRINT_PATTERN.matcher(fingerprint).matches()) {
            throw new IllegalArgumentException(
                    "A pinned SHA256: SSH host key fingerprint (e.g., SHA256:...) is required for SFTP connections.");
        }
        String password = settings.getOrDefault(KEY_PASSWORD, "");
        if (password == null) {
            password = "";
        }
        String privateKeyPem = firstNonBlank(settings, KEY_PRIVATE_KEY_PEM, "private_key_pem");
        String outboundPath = firstNonBlank(settings, KEY_OUTBOUND_PATH, "outbound_path");
        String inboundPath = firstNonBlank(settings, KEY_INBOUND_PATH, "inbound_path");
        return new ParsedSettings(host, port, username, password, privateKeyPem, fingerprint, outboundPath, inboundPath);
    }

    private List<InetAddress> validateEgressHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException("SFTP host is required.");
        }
        String host = rawHost.trim();
        if (host.length() > MAX_HOST_LENGTH) {
            throw new IllegalArgumentException("SFTP host exceeds maximum length.");
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == '@' || c == '/' || c == '?' || c == '#') {
                throw new IllegalArgumentException("SFTP host contains disallowed characters.");
            }
        }
        List<InetAddress> addresses = resolveAddresses(host);
        for (InetAddress addr : addresses) {
            if (isBlockedAddress(addr, allowLoopbackForTest)) {
                throw new SecurityException(
                        "SFTP egress blocked by SSRF policy: target address is not a permitted public endpoint.");
            }
        }
        return List.copyOf(addresses);
    }

    private List<InetAddress> resolveAddresses(String host) {
        if (host.startsWith("[") || host.indexOf(':') >= 0) {
            String inner = host;
            if (host.startsWith("[")) {
                if (!host.endsWith("]") || host.length() < 4) {
                    throw new IllegalArgumentException("Invalid IPv6 SFTP host literal.");
                }
                inner = host.substring(1, host.length() - 1);
            }
            if (inner.indexOf('%') >= 0) {
                throw new IllegalArgumentException("Zone-scoped IPv6 literals are not permitted.");
            }
            try {
                return List.of(InetAddress.ofLiteral(inner));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("Invalid IPv6 SFTP host literal.", ex);
            }
        }

        String[] labels = host.split("\\.", -1);
        String lastLabel = labels[labels.length - 1];
        if (NUMERIC_LABEL.matcher(lastLabel).matches()) {
            if (!CANONICAL_IPV4.matcher(host).matches()) {
                throw new IllegalArgumentException("Non-canonical numeric IP literals are rejected by SFTP SSRF policy.");
            }
            return List.of(InetAddress.ofLiteral(host));
        }

        String lower = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(lower) || lower.endsWith(".localhost")) {
            return List.of(InetAddress.ofLiteral("127.0.0.1"));
        }
        if (labels.length < 2) {
            throw new IllegalArgumentException("SFTP host must be a fully-qualified hostname or canonical IP address.");
        }
        for (String label : labels) {
            if (label.isEmpty() || label.length() > MAX_LABEL_LENGTH
                    || label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
                throw new IllegalArgumentException("Invalid SFTP hostname.");
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-';
                if (!ok) {
                    throw new IllegalArgumentException("Invalid SFTP hostname.");
                }
            }
        }
        try {
            InetAddress[] resolved = dnsResolver.resolve(lower);
            if (resolved == null || resolved.length == 0) {
                throw new SecurityException("SFTP host DNS resolution returned no addresses.");
            }
            List<InetAddress> out = new ArrayList<>(resolved.length);
            for (InetAddress addr : resolved) {
                if (addr == null) {
                    throw new SecurityException("SFTP host DNS resolution returned an invalid address.");
                }
                out.add(addr);
            }
            return out;
        } catch (UnknownHostException ex) {
            throw new SecurityException("Unable to resolve SFTP hostname: " + host, ex);
        }
    }

    private static boolean isBlockedAddress(InetAddress address, boolean allowLoopbackForTest) {
        byte[] b = address.getAddress();
        if (b.length == 4) {
            return isBlockedIpv4(b, 0, allowLoopbackForTest);
        }
        if (b.length == 16) {
            return isBlockedIpv6(b, allowLoopbackForTest);
        }
        return true;
    }

    private static boolean isBlockedIpv4(byte[] b, int offset, boolean allowLoopbackForTest) {
        int a0 = b[offset] & 0xFF;
        int a1 = b[offset + 1] & 0xFF;
        int a2 = b[offset + 2] & 0xFF;
        if (a0 == 127) {
            return !allowLoopbackForTest;
        }
        if (a0 == 0) return true;
        if (a0 == 10) return true;
        if (a0 == 100 && (a1 & 0xC0) == 64) return true;
        if (a0 == 169 && a1 == 254) return true;
        if (a0 == 172 && a1 >= 16 && a1 <= 31) return true;
        if (a0 == 192 && a1 == 168) return true;
        if (a0 == 192 && a1 == 0 && (a2 == 0 || a2 == 2)) return true;
        if (a0 == 198 && (a1 == 18 || a1 == 19)) return true;
        if (a0 == 198 && a1 == 51 && a2 == 100) return true;
        if (a0 == 203 && a1 == 0 && a2 == 113) return true;
        if (a0 >= 224) return true;
        return false;
    }

    private static boolean isBlockedIpv6(byte[] b, boolean allowLoopbackForTest) {
        if (allZeroBytes(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
            return isBlockedIpv4(b, 12, allowLoopbackForTest);
        }
        if (allZeroBytes(b, 0, 15)) {
            return b[15] == 1 ? !allowLoopbackForTest : true;
        }
        if (allZeroBytes(b, 0, 12)) {
            return true;
        }
        if (b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B
                && allZeroBytes(b, 4, 12)) {
            return isBlockedIpv4(b, 12, allowLoopbackForTest);
        }
        if ((b[0] & 0xE0) != 0x20) {
            return true;
        }
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b2 = b[2] & 0xFF;
        int b3 = b[3] & 0xFF;
        return b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8;
    }

    private static boolean allZeroBytes(byte[] b, int start, int endExclusive) {
        for (int i = start; i < endExclusive; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeSha256Fingerprint(String fingerprint) {
        String trimmed = fingerprint == null ? "" : fingerprint.trim();
        if (!trimmed.startsWith("SHA256:")) {
            return trimmed;
        }
        int end = trimmed.length();
        while (end > "SHA256:".length() && trimmed.charAt(end - 1) == '=') {
            end--;
        }
        return trimmed.substring(0, end);
    }

    private static String firstNonBlank(Map<String, String> settings, String... keys) {
        for (String key : keys) {
            String value = settings.get(key);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static String sanitizeFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            throw new IllegalArgumentException("Export file name is required.");
        }
        String trimmed = fileName.trim();
        if (".".equals(trimmed) || "..".equals(trimmed) || trimmed.contains("..")) {
            throw new IllegalArgumentException("Export file name must not contain path traversal.");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || c == '\r' || c == '\n') {
                throw new IllegalArgumentException("Export file name must not contain directory separators or control characters.");
            }
        }
        return trimmed;
    }

    private static String sanitizeRemotePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("SFTP remote path is required.");
        }
        String trimmed = rawPath.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '\0' || c == '\r' || c == '\n' || c == '\\') {
                throw new IllegalArgumentException("SFTP remote path contains disallowed characters.");
            }
        }
        for (String segment : trimmed.split("/")) {
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("SFTP remote path must not contain '..' traversal segments.");
            }
        }
        return trimmed;
    }

    private static String joinRemoteDirAndFile(String dir, String fileName) {
        if (".".equals(dir)) {
            return fileName;
        }
        if (dir.endsWith("/")) {
            return dir + fileName;
        }
        return dir + "/" + fileName;
    }

    private static boolean isSupportedFeedFileName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains(".tmp-")) {
            return false;
        }
        return lower.endsWith(".csv") || lower.endsWith(".tsv");
    }

    private static Duration requirePositive(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive.");
        }
        return duration;
    }

    private record ParsedSettings(
            String host,
            int port,
            String username,
            String password,
            String privateKeyPem,
            String hostKeyFingerprint,
            String outboundPath,
            String inboundPath) {}

    private record RemoteCandidate(String fileName, long modifyTimeMillis, long size) {}

    @FunctionalInterface
    private interface SftpOperation<T> {
        T execute(SftpClient sftp) throws IOException;
    }
}
