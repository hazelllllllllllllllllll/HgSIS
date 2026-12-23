package org.hydrogen.domain.transportation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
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
import org.hydrogen.domain.transportation.TransportSftpSyncService.HostKeyVerifiedTransport;
import org.hydrogen.domain.transportation.TransportSftpSyncService.SftpCredentials;

/**
 * Pure-Java Apache MINA SSHD implementation of {@link HostKeyVerifiedTransport} with mandatory
 * {@code SHA256:} host-key pinning, pre-resolved SSRF-safe IP dialing, in-memory key loading,
 * atomic temp-file upload + rename, and bounded 20 MB CSV/TSV downloads.
 */
public final class MinaSshdHostKeyVerifiedTransport implements HostKeyVerifiedTransport {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_AUTH_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_SFTP_CHANNEL_TIMEOUT = Duration.ofSeconds(15);
    public static final int MAX_DOWNLOAD_BYTES = 20 * 1024 * 1024;
    private static final int IO_BUFFER_SIZE = 16_384;
    private static final int SFTP_V5 = 5;

    private final Duration connectTimeout;
    private final Duration authTimeout;
    private final Duration sftpChannelTimeout;

    public MinaSshdHostKeyVerifiedTransport() {
        this(DEFAULT_CONNECT_TIMEOUT, DEFAULT_AUTH_TIMEOUT, DEFAULT_SFTP_CHANNEL_TIMEOUT);
    }

    public MinaSshdHostKeyVerifiedTransport(
            Duration connectTimeout, Duration authTimeout, Duration sftpChannelTimeout) {
        this.connectTimeout = requirePositive(connectTimeout, "connectTimeout");
        this.authTimeout = requirePositive(authTimeout, "authTimeout");
        this.sftpChannelTimeout = requirePositive(sftpChannelTimeout, "sftpChannelTimeout");
    }

    @Override
    public String probeHostKeyFingerprint(InetAddress validatedAddress, int port, SftpCredentials creds)
            throws IOException {
        Objects.requireNonNull(validatedAddress, "validatedAddress");
        Objects.requireNonNull(creds, "creds");
        String pinned = TransportSftpSyncService.requirePinnedHostKeyFingerprint(creds.hostKeyFingerprint());
        return withVerifiedSftp(validatedAddress, port, creds, pinned, (sftp, verifiedPresented) -> {
            boolean checkedDir = false;
            if (creds.outboundPath() != null && !creds.outboundPath().isBlank()) {
                verifyRemoteDirectory(sftp, sanitizeRemotePath(creds.outboundPath()));
                checkedDir = true;
            }
            if (creds.inboundPath() != null && !creds.inboundPath().isBlank()) {
                verifyRemoteDirectory(sftp, sanitizeRemotePath(creds.inboundPath()));
                checkedDir = true;
            }
            if (!checkedDir) {
                verifyRemoteDirectory(sftp, ".");
            }
            // Preserve caller's optional trailing '=' padding when normalized SHA256 digests matched,
            // so HostKeyPinnedSftpClient.verifyPresentedHostKey(pinned, returned) stays consistent.
            return normalizeSha256Fingerprint(pinned).equals(normalizeSha256Fingerprint(verifiedPresented))
                    ? pinned
                    : verifiedPresented;
        });
    }

    @Override
    public void upload(InetAddress validatedAddress, int port, SftpCredentials creds, String remotePath, byte[] bytes)
            throws IOException {
        Objects.requireNonNull(validatedAddress, "validatedAddress");
        Objects.requireNonNull(creds, "creds");
        Objects.requireNonNull(bytes, "bytes");
        String targetPath = sanitizeRemotePath(remotePath);
        String pinned = TransportSftpSyncService.requirePinnedHostKeyFingerprint(creds.hostKeyFingerprint());

        withVerifiedSftp(validatedAddress, port, creds, pinned, (sftp, ignored) -> {
            String tempPath = targetPath + ".tmp-" + UUID.randomUUID();
            boolean uploaded = false;
            try {
                try (OutputStream out = sftp.write(
                        tempPath,
                        SftpClient.OpenMode.Write,
                        SftpClient.OpenMode.Create,
                        SftpClient.OpenMode.Truncate)) {
                    out.write(bytes);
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
                        // Best-effort temp-file cleanup on failed upload.
                    }
                }
            }
        });
    }

    @Override
    public Optional<byte[]> downloadLatest(
            InetAddress validatedAddress, int port, SftpCredentials creds, String remotePath) throws IOException {
        Objects.requireNonNull(validatedAddress, "validatedAddress");
        Objects.requireNonNull(creds, "creds");
        if (remotePath == null || remotePath.isBlank()) {
            return Optional.empty();
        }
        String dirPath = sanitizeRemotePath(remotePath);
        String pinned = TransportSftpSyncService.requirePinnedHostKeyFingerprint(creds.hostKeyFingerprint());

        return withVerifiedSftp(validatedAddress, port, creds, pinned, (sftp, ignored) -> {
            List<RemoteCandidate> candidates = new ArrayList<>();
            for (SftpClient.DirEntry entry : sftp.readDir(dirPath)) {
                String name = entry.getFilename();
                if (name == null || ".".equals(name) || "..".equals(name)) {
                    continue;
                }
                SftpClient.Attributes attrs = entry.getAttributes();
                if (attrs == null || !attrs.isRegularFile()) {
                    continue;
                }
                if (!isSupportedFeedFileName(name)) {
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
            String entryPath = joinRemoteDirAndFile(dirPath, latest.fileName());
            byte[] data = readBoundedBytes(sftp, entryPath, MAX_DOWNLOAD_BYTES);
            return Optional.of(data);
        });
    }

    private <T> T withVerifiedSftp(
            InetAddress validatedAddress,
            int port,
            SftpCredentials creds,
            String pinnedFingerprint,
            SftpOperation<T> operation) throws IOException {
        String username = creds.username() == null ? "" : creds.username().trim();
        if (username.isEmpty()) {
            throw new IllegalArgumentException("SFTP username is required.");
        }
        boolean hasPrivateKey = creds.privateKeyPem() != null && !creds.privateKeyPem().isBlank();
        boolean hasPassword = creds.password() != null && !creds.password().isBlank();
        if (!hasPrivateKey && !hasPassword) {
            throw new IOException("SFTP authentication requires either an SSH private key or a password.");
        }

        String normalizedPinned = normalizeSha256Fingerprint(pinnedFingerprint);
        AtomicReference<String> verifiedPresented = new AtomicReference<>();
        AtomicReference<SecurityException> hostKeyFailure = new AtomicReference<>();

        ServerKeyVerifier pinningVerifier = (ClientSession session, SocketAddress remoteAddress, PublicKey serverKey) -> {
            if (serverKey == null) {
                hostKeyFailure.compareAndSet(null, new SecurityException(
                        "Remote SFTP server did not present an SSH host public key."));
                return false;
            }
            String presented = KeyUtils.getFingerPrint(BuiltinDigests.sha256, serverKey);
            if (presented == null || presented.isBlank()) {
                hostKeyFailure.compareAndSet(null, new SecurityException(
                        "Unable to compute SHA256: SSH host key fingerprint for remote SFTP server."));
                return false;
            }
            try {
                TransportSftpSyncService.verifyPresentedHostKey(
                        normalizedPinned, normalizeSha256Fingerprint(presented));
                verifiedPresented.set(presented.trim());
                return true;
            } catch (SecurityException ex) {
                hostKeyFailure.compareAndSet(null, ex);
                return false;
            } catch (RuntimeException ex) {
                hostKeyFailure.compareAndSet(null, new SecurityException(
                        "Remote SFTP server host key verification failed.", ex));
                return false;
            }
        };

        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
            client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
            client.setServerKeyVerifier(pinningVerifier);
            SftpModuleProperties.SFTP_CHANNEL_OPEN_TIMEOUT.set(client, sftpChannelTimeout);
            client.start();

            try (ClientSession session = client
                    .connect(username, validatedAddress.getHostAddress(), port)
                    .verify(connectTimeout)
                    .getSession()) {

                // Complete KEX and verify the pinned SHA256: host key BEFORE attaching any credentials.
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
                    for (KeyPair keyPair : loadInMemoryPrivateKey(creds.privateKeyPem(), creds.password())) {
                        session.addPublicKeyIdentity(keyPair);
                    }
                }
                if (hasPassword) {
                    session.addPasswordIdentity(creds.password());
                }

                session.auth().verify(authTimeout);
                if (hostKeyFailure.get() != null) {
                    throw hostKeyFailure.get();
                }

                try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session)) {
                    return operation.execute(sftp, verifiedPresented.get());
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
        FilePasswordProvider passwordProvider = (passphrase != null && !passphrase.isBlank())
                ? FilePasswordProvider.of(passphrase)
                : null;
        try (ByteArrayInputStream in = new ByteArrayInputStream(keyBytes)) {
            Iterable<KeyPair> loaded = SecurityUtils.loadKeyPairIdentities(
                    null, () -> "sftp-private-key", in, passwordProvider);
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
            java.util.Arrays.fill(keyBytes, (byte) 0);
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
                // Target may not exist or cannot be removed; retry rename to surface the real error.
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

    static String normalizeSha256Fingerprint(String fingerprint) {
        if (fingerprint == null) {
            return "";
        }
        String trimmed = fingerprint.trim();
        if (!trimmed.startsWith("SHA256:")) {
            return trimmed;
        }
        int end = trimmed.length();
        while (end > "SHA256:".length() && trimmed.charAt(end - 1) == '=') {
            end--;
        }
        return trimmed.substring(0, end);
    }

    private static boolean isSupportedFeedFileName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains(".tmp-")) {
            return false;
        }
        return lower.endsWith(".csv") || lower.endsWith(".tsv");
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

    private static Duration requirePositive(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive.");
        }
        return duration;
    }

    private record RemoteCandidate(String fileName, long modifyTimeMillis, long size) {}

    @FunctionalInterface
    private interface SftpOperation<T> {
        T execute(SftpClient sftp, String verifiedPresentedFingerprint) throws IOException;
    }
}
