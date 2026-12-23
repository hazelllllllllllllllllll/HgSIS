package org.hydrogen.feeds.wayne;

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
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.hydrogen.spi.transportation.TransportationSyncTransportProvider.ConnectionCheckResult;
import org.hydrogen.spi.transportation.TransportationSyncTransportProvider.PulledFile;
import org.hydrogen.spi.transportation.TransportationSyncTransportProvider.TransportResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Live loopback integration tests for {@link PinnedSftpFeedTransport} against an embedded Apache MINA
 * {@link SshServer}, proving SHA256 host-key pinning, password/key auth, atomic push, bounded pull,
 * and SSRF egress blocking.
 */
class PinnedSftpFeedTransportTest {

    private static final String TEST_USER = "wayne_feed_sftp";
    private static final String TEST_PASS = "WaynePinnedPass!2026";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-20T06:00:00Z"), ZoneOffset.UTC);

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
    void exposesStableProviderId() {
        assertThat(new PinnedSftpFeedTransport().providerId()).isEqualTo("wayne-pinned-sftp");
    }

    @Test
    void passwordAuthWithMatchingPinnedHostKeySupportsProbeAtomicPushAndPullLatest() throws Exception {
        PinnedSftpFeedTransport transport = new PinnedSftpFeedTransport(true, InetAddress::getAllByName, FIXED_CLOCK);
        Map<String, String> settings = baseSettings("127.0.0.1", serverFingerprint + "=");
        settings.put(PinnedSftpFeedTransport.KEY_PASSWORD, TEST_PASS);

        ConnectionCheckResult check = transport.testConnection(settings);
        assertThat(check.ok()).isTrue();
        assertThat(check.checkedAt()).isEqualTo(FIXED_CLOCK.instant());

        byte[] exportCsv = "student_id,meal_plan\r\n1001,standard\r\n".getBytes(StandardCharsets.UTF_8);
        TransportResult push = transport.pushExport(settings, "nutrition-oakridge.csv", exportCsv);
        assertThat(push.ok()).isTrue();
        assertThat(push.remotePath()).isEqualTo("/outbound/nutrition-oakridge.csv");
        assertThat(Files.readAllBytes(sftpRoot.resolve("outbound/nutrition-oakridge.csv"))).isEqualTo(exportCsv);
        try (var list = Files.list(sftpRoot.resolve("outbound"))) {
            assertThat(list.map(p -> p.getFileName().toString()).toList()).containsExactly("nutrition-oakridge.csv");
        }

        // Empty inbound returns Optional.empty().
        assertThat(transport.pullLatestAssignments(settings)).isEmpty();

        Path older = sftpRoot.resolve("inbound/polyplot-old.csv");
        Path newer = sftpRoot.resolve("inbound/polyplot-new.csv");
        Files.writeString(older, "student_id,route\n1001,OLD\n", StandardCharsets.UTF_8);
        Files.writeString(newer, "student_id,route\n1001,NEW\n", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(older, FileTime.from(Instant.parse("2026-10-01T08:00:00Z")));
        Files.setLastModifiedTime(newer, FileTime.from(Instant.parse("2026-10-02T08:00:00Z")));

        Optional<PulledFile> pulled = transport.pullLatestAssignments(settings);
        assertThat(pulled).isPresent();
        assertThat(pulled.get().fileName()).isEqualTo("polyplot-new.csv");
        assertThat(new String(pulled.get().content(), StandardCharsets.UTF_8)).contains("1001,NEW");
    }

    @Test
    void privateKeyAuthWithMatchingPinnedHostKeySucceedsWithoutPassword() throws Exception {
        PinnedSftpFeedTransport transport = new PinnedSftpFeedTransport(true, InetAddress::getAllByName, FIXED_CLOCK);
        Map<String, String> settings = baseSettings("127.0.0.1", serverFingerprint);
        settings.put(PinnedSftpFeedTransport.KEY_PRIVATE_KEY_PEM, clientPrivateKeyPem);

        assertThat(transport.testConnection(settings).ok()).isTrue();

        byte[] payload = "patron_id,school\r\nP-100,05210\r\n".getBytes(StandardCharsets.UTF_8);
        TransportResult push = transport.pushExport(settings, "library-patrons.csv", payload);
        assertThat(push.ok()).isTrue();
        assertThat(Files.readAllBytes(sftpRoot.resolve("outbound/library-patrons.csv"))).isEqualTo(payload);
    }

    @Test
    void mismatchedHostKeyFingerprintFailsClosedBeforeAuthenticationRuns() {
        PinnedSftpFeedTransport transport = new PinnedSftpFeedTransport(true, InetAddress::getAllByName, FIXED_CLOCK);
        Map<String, String> settings = baseSettings("127.0.0.1", "SHA256:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB");
        settings.put(PinnedSftpFeedTransport.KEY_PASSWORD, TEST_PASS);

        ConnectionCheckResult check = transport.testConnection(settings);
        assertThat(check.ok()).isFalse();
        assertThat(check.message()).contains("host key fingerprint");
        assertThat(authAttempts.get()).isZero();

        assertThatThrownBy(() -> transport.pushExport(settings, "blocked.csv", new byte[] {1}))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("host key fingerprint");
        assertThat(authAttempts.get()).isZero();

        assertThatThrownBy(() -> transport.pullLatestAssignments(settings))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("host key fingerprint");
        assertThat(authAttempts.get()).isZero();
    }

    @Test
    void productionTransportBlocksSsrfTargetsAndPathTraversalBeforeOpeningAnySocket() {
        PinnedSftpFeedTransport prodTransport = new PinnedSftpFeedTransport(
                false,
                host -> {
                    if ("rebind.wayne.test".equals(host)) {
                        return new InetAddress[] { InetAddress.ofLiteral("169.254.169.254") };
                    }
                    return new InetAddress[] { InetAddress.ofLiteral("127.0.0.1") };
                },
                FIXED_CLOCK);

        for (String blockedHost : List.of(
                "127.0.0.1", "localhost", "169.254.169.254", "10.0.0.1",
                "172.16.0.1", "192.168.1.1", "[::1]", "[fe80::1]", "[fc00::1]", "rebind.wayne.test")) {
            Map<String, String> settings = baseSettings(blockedHost, serverFingerprint);
            settings.put(PinnedSftpFeedTransport.KEY_PASSWORD, TEST_PASS);

            ConnectionCheckResult check = prodTransport.testConnection(settings);
            assertThat(check.ok()).as("SSRF guard must block %s", blockedHost).isFalse();
            assertThat(check.message()).contains("SSRF");

            assertThatThrownBy(() -> prodTransport.pushExport(settings, "export.csv", new byte[] {1}))
                    .as("pushExport must block SSRF target %s", blockedHost)
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> prodTransport.pullLatestAssignments(settings))
                    .as("pullLatestAssignments must block SSRF target %s", blockedHost)
                    .isInstanceOf(SecurityException.class);
        }
        assertThat(authAttempts.get()).isZero();

        // Reject path traversal in export file name and missing SHA256 host key.
        PinnedSftpFeedTransport testTransport = new PinnedSftpFeedTransport(true, InetAddress::getAllByName, FIXED_CLOCK);
        Map<String, String> validSettings = baseSettings("127.0.0.1", serverFingerprint);
        validSettings.put(PinnedSftpFeedTransport.KEY_PASSWORD, TEST_PASS);
        assertThatThrownBy(() -> testTransport.pushExport(validSettings, "../escape.csv", new byte[] {1}))
                .isInstanceOf(IllegalArgumentException.class);

        Map<String, String> missingPin = baseSettings("127.0.0.1", "");
        missingPin.put(PinnedSftpFeedTransport.KEY_PASSWORD, TEST_PASS);
        assertThat(testTransport.testConnection(missingPin).ok()).isFalse();
        assertThatThrownBy(() -> testTransport.pushExport(missingPin, "export.csv", new byte[] {1}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SHA256:");
    }

    private Map<String, String> baseSettings(String host, String fingerprint) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put(PinnedSftpFeedTransport.KEY_HOST, host);
        map.put(PinnedSftpFeedTransport.KEY_PORT, Integer.toString(port));
        map.put(PinnedSftpFeedTransport.KEY_USERNAME, TEST_USER);
        map.put(PinnedSftpFeedTransport.KEY_HOST_KEY_FINGERPRINT, fingerprint);
        map.put(PinnedSftpFeedTransport.KEY_OUTBOUND_PATH, "/outbound");
        map.put(PinnedSftpFeedTransport.KEY_INBOUND_PATH, "/inbound");
        return map;
    }

    private static String toPkcs8Pem(PrivateKey privateKey) {
        String encoded = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(privateKey.getEncoded());
        return "-----BEGIN PRIVATE KEY-----\n" + encoded + "\n-----END PRIVATE KEY-----\n";
    }
}
