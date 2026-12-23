package org.hydrogen.domain.transportation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.hydrogen.domain.transportation.TransportSftpSyncService.HostKeyPinnedSftpClient;
import org.hydrogen.domain.transportation.TransportSftpSyncService.SftpConnectionCheck;
import org.hydrogen.domain.transportation.TransportSftpSyncService.SftpCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Live loopback integration tests for {@link MinaSshdHostKeyVerifiedTransport} and
 * {@link HostKeyPinnedSftpClient} against an embedded Apache MINA {@link SshServer}.
 */
class MinaSshdSftpIntegrationTest {

    private static final String TEST_USER = "oakridge_sftp";
    private static final String TEST_PASS = "SftpIntegrationPass!2026";

    @TempDir
    Path sftpRoot;

    private SshServer server;
    private int port;
    private String serverFingerprint;
    private KeyPair clientKeyPair;
    private String clientPrivateKeyPem;
    private final AtomicInteger authAttempts = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(sftpRoot.resolve("outbound"));
        Files.createDirectories(sftpRoot.resolve("inbound"));

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair hostKeyPair = kpg.generateKeyPair();
        serverFingerprint = KeyUtils.getFingerPrint(BuiltinDigests.sha256, hostKeyPair.getPublic());

        clientKeyPair = kpg.generateKeyPair();
        clientPrivateKeyPem = toPkcs8Pem(clientKeyPair.getPrivate());

        authAttempts.set(0);
        server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        server.setKeyPairProvider(KeyPairProvider.wrap(hostKeyPair));
        server.setPasswordAuthenticator((username, password, session) -> {
            authAttempts.incrementAndGet();
            return TEST_USER.equals(username) && TEST_PASS.equals(password);
        });
        server.setPublickeyAuthenticator((username, key, session) -> {
            authAttempts.incrementAndGet();
            return TEST_USER.equals(username)
                    && key != null
                    && Arrays.equals(clientKeyPair.getPublic().getEncoded(), key.getEncoded());
        });
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory.Builder().build()));
        server.setFileSystemFactory(new VirtualFileSystemFactory(sftpRoot));
        server.start();
        port = server.getPort();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.stop(true);
        }
    }

    @Test
    void passwordAuthWithMatchingPinnedHostKeySucceedsForProbeAtomicUploadAndDownloadLatest() throws Exception {
        HostKeyPinnedSftpClient client = new HostKeyPinnedSftpClient(
                new MinaSshdHostKeyVerifiedTransport(), true, InetAddress::getAllByName);

        // Include optional trailing '=' padding to verify constant-time normalization compatibility.
        String paddedFingerprint = serverFingerprint + "=";
        SftpCredentials creds = new SftpCredentials(
                "127.0.0.1", port, TEST_USER, TEST_PASS, null,
                "/outbound", "/inbound", paddedFingerprint);

        SftpConnectionCheck check = client.testConnection(creds);
        assertThat(check.ok()).isTrue();
        assertThat(check.status()).isEqualTo("ok");

        // Atomic upload creates final CSV with zero lingering .tmp-* files and overwrites cleanly.
        byte[] firstCsv = "StudentID,RouteID\r\nC-1001,R-01\r\n".getBytes(StandardCharsets.UTF_8);
        client.uploadFile(creds, "/outbound/roster.csv", firstCsv);
        assertThat(Files.readAllBytes(sftpRoot.resolve("outbound/roster.csv"))).isEqualTo(firstCsv);
        try (var list = Files.list(sftpRoot.resolve("outbound"))) {
            assertThat(list.map(p -> p.getFileName().toString()).toList()).containsExactly("roster.csv");
        }

        byte[] updatedCsv = "StudentID,RouteID\r\nC-1001,R-02\r\n".getBytes(StandardCharsets.UTF_8);
        client.uploadFile(creds, "/outbound/roster.csv", updatedCsv);
        assertThat(Files.readAllBytes(sftpRoot.resolve("outbound/roster.csv"))).isEqualTo(updatedCsv);

        // Empty inbound directory returns Optional.empty().
        assertThat(client.downloadLatestFile(creds, "/inbound")).isEmpty();

        // Populate inbound with older CSV, newer TSV, and ignored non-feed/dir entries.
        Path olderCsv = sftpRoot.resolve("inbound/routes-old.csv");
        Path newerTsv = sftpRoot.resolve("inbound/routes-new.tsv");
        Path ignoredTxt = sftpRoot.resolve("inbound/readme.txt");
        Files.writeString(olderCsv, "StudentID,RouteID\nC-1001,OLD\n", StandardCharsets.UTF_8);
        Files.writeString(newerTsv, "StudentID\tRouteID\nC-1001\tNEW\n", StandardCharsets.UTF_8);
        Files.writeString(ignoredTxt, "ignore me", StandardCharsets.UTF_8);
        Files.createDirectories(sftpRoot.resolve("inbound/archive"));

        Files.setLastModifiedTime(olderCsv, FileTime.from(Instant.parse("2026-09-01T08:00:00Z")));
        Files.setLastModifiedTime(newerTsv, FileTime.from(Instant.parse("2026-09-02T08:00:00Z")));
        Files.setLastModifiedTime(ignoredTxt, FileTime.from(Instant.parse("2026-09-03T08:00:00Z")));

        Optional<byte[]> downloaded = client.downloadLatestFile(creds, "/inbound");
        assertThat(downloaded).isPresent();
        assertThat(new String(downloaded.get(), StandardCharsets.UTF_8)).contains("C-1001\tNEW");
    }

    @Test
    void inMemoryPrivateKeyAuthWithMatchingPinnedHostKeySucceedsWithoutPassword() throws Exception {
        HostKeyPinnedSftpClient client = new HostKeyPinnedSftpClient(
                new MinaSshdHostKeyVerifiedTransport(), true, InetAddress::getAllByName);

        SftpCredentials keyCreds = new SftpCredentials(
                "127.0.0.1", port, TEST_USER, null, clientPrivateKeyPem,
                "/outbound", "/inbound", serverFingerprint);

        SftpConnectionCheck check = client.testConnection(keyCreds);
        assertThat(check.ok()).isTrue();
        assertThat(check.status()).isEqualTo("ok");

        byte[] payload = "StudentID,Grade\r\nC-2001,04\r\n".getBytes(StandardCharsets.UTF_8);
        client.uploadFile(keyCreds, "/outbound/key-auth-export.csv", payload);
        assertThat(Files.readAllBytes(sftpRoot.resolve("outbound/key-auth-export.csv"))).isEqualTo(payload);

        Path inboundFile = sftpRoot.resolve("inbound/assignments.csv");
        Files.writeString(inboundFile, "StudentID,BusNo\nC-2001,42\n", StandardCharsets.UTF_8);
        Optional<byte[]> pulled = client.downloadLatestFile(keyCreds, "/inbound");
        assertThat(pulled).isPresent();
        assertThat(new String(pulled.get(), StandardCharsets.UTF_8)).contains("C-2001,42");
    }

    @Test
    void mismatchedHostKeyFingerprintFailsClosedBeforeAuthenticationRuns() {
        HostKeyPinnedSftpClient client = new HostKeyPinnedSftpClient(
                new MinaSshdHostKeyVerifiedTransport(), true, InetAddress::getAllByName);

        String wrongFingerprint = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        SftpCredentials wrongCreds = new SftpCredentials(
                "127.0.0.1", port, TEST_USER, TEST_PASS, clientPrivateKeyPem,
                "/outbound", "/inbound", wrongFingerprint);

        SftpConnectionCheck check = client.testConnection(wrongCreds);
        assertThat(check.ok()).isFalse();
        assertThat(check.status()).isEqualTo("failed");
        assertThat(check.message()).contains("host key fingerprint");
        assertThat(authAttempts.get())
                .as("SSH authentication must never run when the pinned SHA256 host key mismatches")
                .isZero();

        assertThatThrownBy(() -> client.uploadFile(wrongCreds, "/outbound/blocked.csv", new byte[] {1, 2}))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("host key fingerprint");
        assertThat(authAttempts.get()).isZero();

        assertThatThrownBy(() -> client.downloadLatestFile(wrongCreds, "/inbound"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("host key fingerprint");
        assertThat(authAttempts.get()).isZero();
    }

    @Test
    void productionModeBlocksSsrfTargetsBeforeOpeningAnySocket() {
        HostKeyPinnedSftpClient prodClient = new HostKeyPinnedSftpClient(
                new MinaSshdHostKeyVerifiedTransport(),
                false,
                host -> {
                    if ("rebind.contractor.test".equals(host)) {
                        return new InetAddress[] { InetAddress.ofLiteral("169.254.169.254") };
                    }
                    return new InetAddress[] { InetAddress.ofLiteral("127.0.0.1") };
                });

        for (String blockedHost : List.of(
                "127.0.0.1", "localhost", "169.254.169.254", "10.0.0.1",
                "172.16.0.1", "192.168.1.1", "[::1]", "[fe80::1]", "[fc00::1]", "rebind.contractor.test")) {
            SftpCredentials creds = new SftpCredentials(
                    blockedHost, port, TEST_USER, TEST_PASS, null,
                    "/outbound", "/inbound", serverFingerprint);

            SftpConnectionCheck check = prodClient.testConnection(creds);
            assertThat(check.ok()).as("SSRF guard must block %s", blockedHost).isFalse();
            assertThat(check.message()).contains("SSRF");

            assertThatThrownBy(() -> prodClient.uploadFile(creds, "/outbound/ssrf.csv", new byte[] {1}))
                    .as("uploadFile must block SSRF target %s", blockedHost)
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> prodClient.downloadLatestFile(creds, "/inbound"))
                    .as("downloadLatestFile must block SSRF target %s", blockedHost)
                    .isInstanceOf(SecurityException.class);
        }
        assertThat(authAttempts.get()).isZero();
    }

    private static String toPkcs8Pem(PrivateKey privateKey) {
        String encoded = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(privateKey.getEncoded());
        return "-----BEGIN PRIVATE KEY-----\n" + encoded + "\n-----END PRIVATE KEY-----\n";
    }
}
