package org.hydrogen.domain.transportation;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.transportation.TransportationAccessService.DeskAccess;
import org.hydrogen.domain.transportation.TransportationModels.ContractorSftpConfigView;
import org.hydrogen.domain.transportation.TransportationModels.IngestRidershipScanRequest;
import org.hydrogen.domain.transportation.TransportationModels.RidershipScanRecord;
import org.hydrogen.domain.transportation.TransportationModels.SaveContractorSftpRequest;
import org.hydrogen.domain.transportation.TransportationModels.SftpSyncRunResult;
import org.hydrogen.domain.transportation.TransportationModels.VendorExportResult;
import org.hydrogen.domain.transportation.TransportationModels.VendorImportResult;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.dr.crypto.WrappedDek;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Encrypted contractor SFTP sync engine and RFID bus-ridership scan ingestion service ({@code V052}).
 *
 * <p>Security &amp; privacy guarantees:
 * <ul>
 *   <li>Encrypts SFTP credentials JSON into {@code dbo.transport_sync_profiles.transport_settings_ciphertext}
 *       and webhook HMAC secrets into {@code dbo.transport_sync_profiles.webhook_secret_ciphertext} using
 *       AES-256-GCM envelope v2 ({@link DistrictEnvelopeCipher}) bound to district + profile + column AAD;</li>
 *   <li>Strict write-only view contract: {@link ContractorSftpConfigView} NEVER returns raw passwords,
 *       private keys, or webhook secrets — only {@code hasPassword}, {@code hasPrivateKey}, and
 *       {@code hasWebhookSecret}; blank secret updates preserve existing encrypted secrets;</li>
 *   <li>Verifies inbound webhook HMAC-SHA256 signatures with constant-time {@link MessageDigest#isEqual};</li>
 *   <li>Deduplicates RFID bus scans idempotently on {@code (source_vendor, external_event_id)} in append-only
 *       {@code dbo.transport_ridership_scans}.</li>
 * </ul>
 */
@Service
public class TransportSftpSyncService {

    public static final String CRYPTO_PURPOSE_SFTP = "transport-sftp-credentials";
    public static final String CRYPTO_PURPOSE_WEBHOOK = "transport-webhook-secret";

    public static final String PROP_SFTP_KEK = "hydrogen.transportation.sftp.kek";
    public static final String PROP_SFTP_KEK_VERSION = "hydrogen.transportation.sftp.kek-version";

    public static final Set<String> VALID_CONTRACTOR_BRANDS = Set.of(
            "durham", "first_student", "trinity", "district_fleet", "other");
    public static final Set<String> VALID_SFTP_STATUSES = Set.of("ok", "dry_run", "failed", "pending");
    public static final long WEBHOOK_TIMESTAMP_TOLERANCE_SECONDS = 300L;

    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final int DEFAULT_SFTP_PORT = 22;
    private static final int MAX_HOST_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;
    private static final Pattern SHA256_FINGERPRINT_PATTERN = Pattern.compile("^SHA256:[A-Za-z0-9+/=_-]{8,128}$");
    private static final Pattern CANONICAL_IPV4 = Pattern.compile(
            "(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)");
    private static final Pattern NUMERIC_LABEL = Pattern.compile("\\d+|0[xX][0-9a-fA-F]*");
    private static final int BATCH_CHUNK_SIZE = 200;
    private static final int SQL_INVALID_COLUMN_NAME = 207;
    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final int SQL_UNIQUE_INDEX_VIOLATION = 2601;
    private static final int SQL_UNIQUE_KEY_VIOLATION = 2627;
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-transport-sftp-kek";

    private static final Logger log = LoggerFactory.getLogger(TransportSftpSyncService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Decrypted SFTP endpoint credentials passed exclusively to {@link SftpTransferClient} in memory. */
    public record SftpCredentials(
            String host,
            int port,
            String username,
            String password,
            String privateKeyPem,
            String outboundPath,
            String inboundPath,
            String hostKeyFingerprint) {}

    /** Result of a remote SFTP reachability &amp; SSH banner probe. */
    public record SftpConnectionCheck(boolean ok, String status, String message) {}

    /** Pluggable SFTP transfer client for contractor roster uploads and return-feed downloads. */
    public interface SftpTransferClient {
        SftpConnectionCheck testConnection(SftpCredentials creds);

        void uploadFile(SftpCredentials creds, String remotePath, byte[] bytes);

        Optional<byte[]> downloadLatestFile(SftpCredentials creds, String remotePath);
    }

    /** Pluggable DNS resolver boundary for SSRF egress validation and deterministic unit tests. */
    @FunctionalInterface
    public interface SftpDnsResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /**
     * Pluggable SSH/SFTP transport invoked by {@link HostKeyPinnedSftpClient} ONLY AFTER SSRF egress
     * validation and pinned {@code SHA256:} host-key verification succeed.
     */
    public interface HostKeyVerifiedTransport {
        String probeHostKeyFingerprint(InetAddress validatedAddress, int port, SftpCredentials creds) throws IOException;

        void upload(InetAddress validatedAddress, int port, SftpCredentials creds, String remotePath, byte[] bytes)
                throws IOException;

        Optional<byte[]> downloadLatest(InetAddress validatedAddress, int port, SftpCredentials creds, String remotePath)
                throws IOException;
    }

    /**
     * Pure-JDK fail-closed {@link SftpTransferClient} enforcing:
     * <ol>
     *   <li>Mandatory {@code SHA256:} pinned SSH host-key fingerprint ({@link #requirePinnedHostKeyFingerprint});</li>
     *   <li>DNS-resolved SSRF egress guard ({@link #validateSftpEgressHost}) rejecting loopback, link-local
     *       ({@code 169.254.0.0/16}), RFC 1918 private ranges, CGNAT, multicast, and IPv6 ULA/link-local
     *       before opening any socket;</li>
     *   <li>Constant-time {@code SHA256:} host-key verification when a {@link HostKeyVerifiedTransport} is attached,
     *       never opening unpinned raw sockets for file transfers.</li>
     * </ol>
     */
    public static class HostKeyPinnedSftpClient implements SftpTransferClient {

        private static final int TIMEOUT_MS = 4_000;

        private final HostKeyVerifiedTransport transport;
        private final boolean allowLoopbackForTest;
        private final SftpDnsResolver dnsResolver;

        public HostKeyPinnedSftpClient() {
            this(null, false, InetAddress::getAllByName);
        }

        public HostKeyPinnedSftpClient(
                HostKeyVerifiedTransport transport,
                boolean allowLoopbackForTest,
                SftpDnsResolver dnsResolver) {
            this.transport = transport;
            this.allowLoopbackForTest = allowLoopbackForTest;
            this.dnsResolver = dnsResolver != null ? dnsResolver : InetAddress::getAllByName;
        }

        @Override
        public SftpConnectionCheck testConnection(SftpCredentials creds) {
            if (creds == null || creds.host() == null || creds.host().isBlank()) {
                return new SftpConnectionCheck(
                        false, "failed",
                        "SFTP host is not configured. Enter your contractor SFTP hostname and port (usually 22).");
            }
            String host = creds.host().trim();
            int port = creds.port() > 0 ? creds.port() : DEFAULT_SFTP_PORT;
            if (port < 1 || port > 65535) {
                return new SftpConnectionCheck(false, "failed", "SFTP port must be between 1 and 65535.");
            }
            String pinned;
            List<InetAddress> validatedAddresses;
            try {
                pinned = requirePinnedHostKeyFingerprint(creds.hostKeyFingerprint());
                validatedAddresses = validateSftpEgressHost(host, allowLoopbackForTest, dnsResolver);
            } catch (IllegalArgumentException | SecurityException ex) {
                return new SftpConnectionCheck(false, "failed", ex.getMessage());
            }

            InetAddress targetIp = validatedAddresses.getFirst();
            if (transport != null) {
                try {
                    String presented = transport.probeHostKeyFingerprint(targetIp, port, creds);
                    verifyPresentedHostKey(pinned, presented);
                    return new SftpConnectionCheck(
                            true, "ok",
                            "Connected to " + host + ":" + port + " and verified pinned SSH host key fingerprint.");
                } catch (SecurityException ex) {
                    return new SftpConnectionCheck(false, "failed", ex.getMessage());
                } catch (IOException ex) {
                    return new SftpConnectionCheck(
                            false, "failed",
                            "Unable to reach SFTP server " + host + ":" + port + " (" + ex.getClass().getSimpleName()
                                    + "): verify firewall egress allowlist and contractor endpoint settings.");
                }
            }

            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(targetIp, port), TIMEOUT_MS);
                socket.setSoTimeout(TIMEOUT_MS);
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String banner = reader.readLine();
                if (banner != null && banner.startsWith("SSH-2.0-")) {
                    String safeBanner = truncate(banner.replaceAll("[\\r\\n\\u0000-\\u001F]", ""), 120);
                    return new SftpConnectionCheck(
                            true, "ok",
                            "Connected to " + host + ":" + port + " (SSRF-verified IP, pinned SHA256 host key configured) "
                                    + "and verified SSH banner (" + safeBanner + ").");
                }
                return new SftpConnectionCheck(
                        false, "failed",
                        "Connected to " + host + ":" + port + " over TCP, but the endpoint did not send an SSH-2.0 banner.");
            } catch (IOException ex) {
                return new SftpConnectionCheck(
                        false, "failed",
                        "Unable to reach SFTP server " + host + ":" + port + " (" + ex.getClass().getSimpleName()
                                + "): verify firewall egress allowlist and contractor endpoint settings.");
            }
        }

        @Override
        public void uploadFile(SftpCredentials creds, String remotePath, byte[] bytes) {
            Objects.requireNonNull(creds, "creds");
            String host = creds.host() == null ? "" : creds.host().trim();
            int port = creds.port() > 0 ? creds.port() : DEFAULT_SFTP_PORT;
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("SFTP port must be between 1 and 65535.");
            }
            String pinned = requirePinnedHostKeyFingerprint(creds.hostKeyFingerprint());
            List<InetAddress> validatedAddresses = validateSftpEgressHost(host, allowLoopbackForTest, dnsResolver);
            if (transport == null) {
                throw new IllegalStateException(
                        "Live SFTP upload requires a configured HostKeyVerifiedTransport implementation. "
                                + "Use Dry-Run staging mode or register a host-key-verified SFTP transport bean.");
            }
            InetAddress targetIp = validatedAddresses.getFirst();
            try {
                String presented = transport.probeHostKeyFingerprint(targetIp, port, creds);
                verifyPresentedHostKey(pinned, presented);
                transport.upload(targetIp, port, creds, remotePath, bytes);
            } catch (IOException ex) {
                throw new IllegalStateException("SFTP upload failed for " + host + ":" + port + ": " + ex.getMessage(), ex);
            }
        }

        @Override
        public Optional<byte[]> downloadLatestFile(SftpCredentials creds, String remotePath) {
            Objects.requireNonNull(creds, "creds");
            String host = creds.host() == null ? "" : creds.host().trim();
            int port = creds.port() > 0 ? creds.port() : DEFAULT_SFTP_PORT;
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("SFTP port must be between 1 and 65535.");
            }
            String pinned = requirePinnedHostKeyFingerprint(creds.hostKeyFingerprint());
            List<InetAddress> validatedAddresses = validateSftpEgressHost(host, allowLoopbackForTest, dnsResolver);
            if (transport == null) {
                return Optional.empty();
            }
            InetAddress targetIp = validatedAddresses.getFirst();
            try {
                String presented = transport.probeHostKeyFingerprint(targetIp, port, creds);
                verifyPresentedHostKey(pinned, presented);
                return transport.downloadLatest(targetIp, port, creds, remotePath);
            } catch (IOException ex) {
                throw new IllegalStateException("SFTP download failed for " + host + ":" + port + ": " + ex.getMessage(), ex);
            }
        }
    }

    /** Backwards-compatible alias delegating to {@link HostKeyPinnedSftpClient}. */
    public static class TcpProbeSftpClient extends HostKeyPinnedSftpClient {
        public TcpProbeSftpClient() {
            super();
        }
    }

    /** Validates that {@code fingerprint} is a non-blank {@code SHA256:} pinned SSH host-key fingerprint. */
    public static boolean isValidPinnedHostKeyFingerprint(String fingerprint) {
        return fingerprint != null && SHA256_FINGERPRINT_PATTERN.matcher(fingerprint.trim()).matches();
    }

    /** Requires a non-blank {@code SHA256:} pinned SSH host-key fingerprint, throwing {@link IllegalArgumentException} otherwise. */
    public static String requirePinnedHostKeyFingerprint(String fingerprint) {
        if (!isValidPinnedHostKeyFingerprint(fingerprint)) {
            throw new IllegalArgumentException(
                    "A pinned SHA256: SSH host key fingerprint (e.g., SHA256:...) is required for SFTP connections.");
        }
        return fingerprint.trim();
    }

    /** Verifies a server-presented SSH host-key fingerprint against the pinned fingerprint in constant time. */
    public static void verifyPresentedHostKey(String pinnedFingerprint, String presentedFingerprint) {
        String expected = requirePinnedHostKeyFingerprint(pinnedFingerprint);
        if (!isValidPinnedHostKeyFingerprint(presentedFingerprint)) {
            throw new SecurityException("Remote SFTP server did not present a valid SHA256: SSH host key fingerprint.");
        }
        byte[] expBytes = expected.getBytes(StandardCharsets.UTF_8);
        byte[] actBytes = presentedFingerprint.trim().getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expBytes, actBytes)) {
            throw new SecurityException("Remote SFTP server host key fingerprint does not match the pinned SHA256: key.");
        }
    }

    /** DNS-resolved SSRF egress guard for SFTP hosts (fail-closed on private, loopback, link-local, multicast, or ULA IPs). */
    public static List<InetAddress> validateSftpEgressHost(String rawHost, boolean allowLoopbackForTest) {
        return validateSftpEgressHost(rawHost, allowLoopbackForTest, InetAddress::getAllByName);
    }

    public static List<InetAddress> validateSftpEgressHost(
            String rawHost, boolean allowLoopbackForTest, SftpDnsResolver dnsResolver) {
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
        SftpDnsResolver resolver = dnsResolver != null ? dnsResolver : InetAddress::getAllByName;
        List<InetAddress> addresses = resolveSftpAddresses(host, resolver);
        for (InetAddress addr : addresses) {
            if (isBlockedSftpAddress(addr, allowLoopbackForTest)) {
                throw new SecurityException("SFTP egress blocked by SSRF policy: target address is not a permitted public endpoint.");
            }
        }
        return List.copyOf(addresses);
    }

    private static List<InetAddress> resolveSftpAddresses(String host, SftpDnsResolver resolver) {
        // Bracketed or bare IPv6 literal.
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
            InetAddress[] resolved = resolver.resolve(lower);
            if (resolved == null || resolved.length == 0) {
                throw new SecurityException("SFTP host DNS resolution returned no addresses.");
            }
            List<InetAddress> out = new ArrayList<>(resolved.length);
            for (InetAddress a : resolved) {
                if (a == null) {
                    throw new SecurityException("SFTP host DNS resolution returned an invalid address.");
                }
                out.add(a);
            }
            return out;
        } catch (UnknownHostException ex) {
            throw new SecurityException("Unable to resolve SFTP hostname: " + host, ex);
        }
    }

    private static boolean isBlockedSftpAddress(InetAddress address, boolean allowLoopbackForTest) {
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
            return !allowLoopbackForTest; // 127.0.0.0/8 loopback
        }
        if (a0 == 0) return true;                                  // 0.0.0.0/8 unspecified
        if (a0 == 10) return true;                                 // 10.0.0.0/8 RFC 1918
        if (a0 == 100 && (a1 & 0xC0) == 64) return true;           // 100.64.0.0/10 CGNAT
        if (a0 == 169 && a1 == 254) return true;                   // 169.254.0.0/16 link-local / cloud metadata
        if (a0 == 172 && a1 >= 16 && a1 <= 31) return true;        // 172.16.0.0/12 RFC 1918
        if (a0 == 192 && a1 == 168) return true;                   // 192.168.0.0/16 RFC 1918
        if (a0 == 192 && a1 == 0 && (a2 == 0 || a2 == 2)) return true;
        if (a0 == 198 && (a1 == 18 || a1 == 19)) return true;
        if (a0 == 198 && a1 == 51 && a2 == 100) return true;
        if (a0 == 203 && a1 == 0 && a2 == 113) return true;
        if (a0 >= 224) return true;                                // 224.0.0.0/4 multicast & 240.0.0.0/4 reserved
        return false;
    }

    private static boolean isBlockedIpv6(byte[] b, boolean allowLoopbackForTest) {
        // ::ffff:a.b.c.d (IPv4-mapped)
        if (allZeroBytes(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
            return isBlockedIpv4(b, 12, allowLoopbackForTest);
        }
        // :: and ::1
        if (allZeroBytes(b, 0, 15)) {
            return b[15] == 1 ? !allowLoopbackForTest : true;
        }
        // ::/96 IPv4-compatible
        if (allZeroBytes(b, 0, 12)) {
            return true;
        }
        // 64:ff9b::/96 NAT64
        if (b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B && allZeroBytes(b, 4, 12)) {
            return isBlockedIpv4(b, 12, allowLoopbackForTest);
        }
        // Reject everything outside global unicast 2000::/3 (blocks fc00::/7 ULA, fe80::/10 link-local, ff00::/8 multicast).
        if ((b[0] & 0xE0) != 0x20) {
            return true;
        }
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b2 = b[2] & 0xFF;
        int b3 = b[3] & 0xFF;
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) {
            return true; // 2001:db8::/32 documentation
        }
        return false;
    }

    private static boolean allZeroBytes(byte[] b, int start, int endExclusive) {
        for (int i = start; i < endExclusive; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private final TransportationAccessService access;
    private final TransportationService transportationService;
    private final DistrictEnvelopeCipher cipher;
    private final SftpTransferClient sftpClient;
    private final Clock clock;
    private final ZoneId districtZone;
    private final ConcurrentHashMap<String, WrappedDek> dekCache = new ConcurrentHashMap<>();

    @Autowired
    public TransportSftpSyncService(
            TransportationAccessService access,
            TransportationService transportationService,
            ObjectProvider<SftpTransferClient> sftpClientProvider,
            ObjectProvider<KeyRing> customKeyRing,
            Environment environment,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this(
                access,
                transportationService,
                buildCipher(environment, customKeyRing),
                sftpClientProvider.getIfAvailable(HostKeyPinnedSftpClient::new),
                Clock.system(ZoneId.of(timeZone)),
                ZoneId.of(timeZone));
    }

    public TransportSftpSyncService(
            TransportationAccessService access,
            TransportationService transportationService,
            DistrictEnvelopeCipher cipher,
            SftpTransferClient sftpClient,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.transportationService = Objects.requireNonNull(transportationService, "transportationService");
        this.cipher = Objects.requireNonNull(cipher, "cipher");
        this.sftpClient = sftpClient != null ? sftpClient : new HostKeyPinnedSftpClient();
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.districtZone = districtZone != null ? districtZone : ZoneId.of("America/Detroit");
    }

    // ---- 1. Contractor SFTP Profile Management (Write-Only Secrets) ------------------------------------

    /**
     * Lists all active routing/contractor sync profiles with strictly write-only SFTP &amp; webhook flags.
     * NEVER returns raw passwords, private keys, or webhook HMAC secrets.
     */
    public List<ContractorSftpConfigView> listContractorProfiles(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canSync()) {
            throw new SecurityException("Not authorized to view contractor SFTP sync profiles.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        String slug = resolveDistrictSlug(jdbc);
        boolean v052 = hasV052ProfileColumns(jdbc);
        List<RawProfileRow> rows = loadAllActiveProfiles(jdbc, v052);
        List<ContractorSftpConfigView> out = new ArrayList<>(rows.size());
        for (RawProfileRow row : rows) {
            out.add(toConfigView(row, slug));
        }
        return List.copyOf(out);
    }

    /**
     * Encrypts and saves contractor SFTP credentials and optional webhook HMAC secret into
     * {@code dbo.transport_sync_profiles}. Blank secret fields preserve existing encrypted secrets.
     */
    public ContractorSftpConfigView saveContractorSftpConfig(
            DataSource ds, long actorUserId, long profileId, SaveContractorSftpRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canSync()) {
            throw new SecurityException("Not authorized to configure contractor SFTP sync settings.");
        }
        if (profileId <= 0) {
            throw new IllegalArgumentException("Sync profile ID is required.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasV052ProfileColumns(jdbc)) {
            throw new IllegalStateException("Contractor SFTP sync configuration requires migration V052.");
        }

        RawProfileRow existing = loadProfileById(jdbc, profileId, true)
                .orElseThrow(() -> new IllegalArgumentException("Sync profile not found: " + profileId));

        String brand = normalizeBrand(req.contractorBrand());
        int port = req.port() <= 0 ? DEFAULT_SFTP_PORT : req.port();
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("SFTP port must be between 1 and 65535.");
        }
        String host = trimToNull(req.host(), 255);
        String username = trimToNull(req.username(), 160);
        String outboundPath = trimToNull(req.outboundPath(), 255);
        String inboundPath = trimToNull(req.inboundPath(), 255);
        String hostKeyFingerprint = trimToNull(req.hostKeyFingerprint(), 255);
        String scheduleCron = trimToNull(req.scheduleCron(), 64);

        if (req.sftpEnabled()) {
            if (host == null) {
                throw new IllegalArgumentException("SFTP host is required when scheduled SFTP sync is enabled.");
            }
            hostKeyFingerprint = requirePinnedHostKeyFingerprint(hostKeyFingerprint);
        } else if (hostKeyFingerprint != null) {
            hostKeyFingerprint = requirePinnedHostKeyFingerprint(hostKeyFingerprint);
        }

        String slug = resolveDistrictSlug(jdbc);
        StoredSftpPayload prev = decryptSftpPayloadSafely(existing.transportSettingsCiphertext(), slug, profileId);

        String effectivePassword = (req.password() != null && !req.password().isBlank())
                ? req.password()
                : (prev != null ? prev.password() : null);
        String effectivePrivateKey = (req.privateKeyPem() != null && !req.privateKeyPem().isBlank())
                ? req.privateKeyPem().trim()
                : (prev != null ? prev.privateKeyPem() : null);

        StoredSftpPayload nextPayload = new StoredSftpPayload(
                safeStr(host),
                port,
                safeStr(username),
                effectivePassword,
                effectivePrivateKey,
                safeStr(outboundPath),
                safeStr(inboundPath),
                safeStr(hostKeyFingerprint));

        String encryptedSettings = encryptValue(
                slug, CRYPTO_PURPOSE_SFTP, sftpAadContext(slug, profileId), JSON.writeValueAsString(nextPayload));

        String effectiveWebhookCipher = existing.webhookSecretCiphertext();
        if (req.webhookSecret() != null && !req.webhookSecret().isBlank()) {
            effectiveWebhookCipher = encryptValue(
                    slug, CRYPTO_PURPOSE_WEBHOOK, webhookAadContext(slug, profileId), req.webhookSecret().trim());
        }

        String finalWebhookCipher = effectiveWebhookCipher;
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.transport_sync_profiles
                        SET contractor_brand = ?,
                            sftp_enabled = ?,
                            schedule_cron = ?,
                            auto_commit_scheduled_import = ?,
                            transport_settings_ciphertext = ?,
                            webhook_secret_ciphertext = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    setNullableString(ps, 1, brand);
                    ps.setBoolean(2, req.sftpEnabled());
                    setNullableString(ps, 3, scheduleCron);
                    ps.setBoolean(4, req.autoCommitScheduledImport());
                    setNullableString(ps, 5, encryptedSettings);
                    setNullableString(ps, 6, finalWebhookCipher);
                    ps.setLong(7, profileId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save contractor SFTP configuration", e);
        }

        RawProfileRow updated = loadProfileById(jdbc, profileId, true)
                .orElseThrow(() -> new IllegalStateException("Sync profile missing after update: " + profileId));
        return toConfigView(updated, slug);
    }

    // ---- 2. SFTP Connection Test, Interactive Run & Scheduled Nightly Run ------------------------------

    /** Probes contractor SFTP connectivity &amp; SSH-2.0 banner and records the sanitized test status. */
    public SftpSyncRunResult testSftpConnection(DataSource ds, long actorUserId, long profileId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canSync()) {
            throw new SecurityException("Not authorized to test contractor SFTP connections.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasV052ProfileColumns(jdbc)) {
            throw new IllegalStateException("Contractor SFTP sync requires migration V052.");
        }
        RawProfileRow profile = loadProfileById(jdbc, profileId, true)
                .orElseThrow(() -> new IllegalArgumentException("Sync profile not found: " + profileId));

        String slug = resolveDistrictSlug(jdbc);
        StoredSftpPayload stored = decryptSftpPayloadSafely(profile.transportSettingsCiphertext(), slug, profileId);
        SftpCredentials creds = stored == null
                ? new SftpCredentials("", DEFAULT_SFTP_PORT, "", null, null, "", "", "")
                : stored.toCredentials();

        SftpConnectionCheck check;
        try {
            check = sftpClient.testConnection(creds);
        } catch (RuntimeException ex) {
            check = new SftpConnectionCheck(false, "failed",
                    "SFTP probe error: " + sanitizeStatusMessage(ex.getMessage()));
        }
        String status = normalizeSftpStatus(check != null ? check.status() : null, check != null && check.ok());
        String message = sanitizeStatusMessage(check != null ? check.message() : "No response from SFTP probe.");
        Instant ranAt = clock.instant();

        updateSyncOutcome(ds, actorUserId, profileId, ranAt, status, message);
        return new SftpSyncRunResult(profile.id(), profile.profileKey(), status, 0, 0, message, ranAt);
    }

    /**
     * Runs an interactive contractor SFTP sync (or dry-run staging run): exports the vendor CSV via
     * {@link TransportationService} + {@link TransportationVendorCodec}, uploads/downloads when live,
     * records batches in {@code dbo.transport_sync_batches}, and updates profile SFTP status metadata.
     */
    public SftpSyncRunResult runSftpSyncNow(DataSource ds, long actorUserId, long profileId, boolean dryRun) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canSync()) {
            throw new SecurityException("Not authorized to run contractor SFTP syncs.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasV052ProfileColumns(jdbc)) {
            throw new IllegalStateException("Contractor SFTP sync requires migration V052.");
        }
        RawProfileRow profile = loadProfileById(jdbc, profileId, true)
                .orElseThrow(() -> new IllegalArgumentException("Sync profile not found: " + profileId));

        return executeProfileSync(ds, actorUserId, profile, dryRun);
    }

    /**
     * Executes scheduled nightly SFTP syncs for all active {@code sftp_enabled = 1} profiles in a district.
     * Invoked by {@code TransportSftpSyncWorker} per active district; returns the number of profiles processed.
     */
    public int runScheduledNightlySyncs(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return 0;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasV052ProfileColumns(jdbc)) {
            return 0;
        }
        List<RawProfileRow> enabled = loadEnabledSftpProfiles(jdbc);
        int processed = 0;
        for (RawProfileRow profile : enabled) {
            try {
                executeProfileSync(ds, null, profile, false);
            } catch (RuntimeException ex) {
                log.warn("Scheduled transportation SFTP sync failed for profile {}", profile.profileKey(), ex);
                updateSyncOutcome(
                        ds, null, profile.id(), clock.instant(), "failed",
                        "Scheduled sync failed: " + sanitizeStatusMessage(ex.getMessage()));
            }
            processed++;
        }
        return processed;
    }

    private SftpSyncRunResult executeProfileSync(
            DataSource ds, Long actorUserId, RawProfileRow profile, boolean dryRun) {
        Instant ranAt = clock.instant();
        JdbcClient jdbc = JdbcClient.create(ds);
        String slug = resolveDistrictSlug(jdbc);

        VendorExportResult exported = (actorUserId != null && actorUserId > 0)
                ? transportationService.exportVendorFeed(ds, actorUserId, profile.profileKey(), null)
                : transportationService.exportVendorFeedForSystem(ds, profile.profileKey());

        if (dryRun) {
            String msg = sanitizeStatusMessage("Dry-run staged " + exported.rowCount() + " student row(s) into "
                    + exported.fileName() + " (batch #" + exported.batchId() + ").");
            updateSyncOutcome(ds, actorUserId, profile.id(), ranAt, "dry_run", msg);
            return new SftpSyncRunResult(
                    profile.id(), profile.profileKey(), "dry_run", exported.rowCount(), 0, msg, ranAt);
        }

        StoredSftpPayload stored = decryptSftpPayloadSafely(profile.transportSettingsCiphertext(), slug, profile.id());
        if (stored == null || stored.host() == null || stored.host().isBlank()) {
            String msg = sanitizeStatusMessage(
                    "No external SFTP host configured; staged " + exported.rowCount()
                            + " row(s) locally in dry-run mode (" + exported.fileName() + ").");
            updateSyncOutcome(ds, actorUserId, profile.id(), ranAt, "dry_run", msg);
            return new SftpSyncRunResult(
                    profile.id(), profile.profileKey(), "dry_run", exported.rowCount(), 0, msg, ranAt);
        }

        SftpCredentials creds = stored.toCredentials();
        String outboundRemotePath = joinRemotePath(creds.outboundPath(), exported.fileName());
        String inboundRemotePath = safeStr(creds.inboundPath());

        int importedRows = 0;
        try {
            sftpClient.uploadFile(creds, outboundRemotePath, exported.content());

            Optional<byte[]> inboundOpt = sftpClient.downloadLatestFile(creds, inboundRemotePath);
            if (inboundOpt.isPresent() && inboundOpt.get().length > 0) {
                String inboundFileName = "sftp-inbound-" + profile.profileKey() + ".csv";
                VendorImportResult imported = (actorUserId != null && actorUserId > 0)
                        ? transportationService.importVendorFeed(
                                ds, actorUserId, profile.profileKey(), inboundFileName,
                                inboundOpt.get(), profile.autoCommitScheduledImport())
                        : transportationService.importVendorFeedForSystem(
                                ds, profile.profileKey(), inboundFileName,
                                inboundOpt.get(), profile.autoCommitScheduledImport());
                importedRows = imported.rowCount();
            }

            String msg = sanitizeStatusMessage("Synced " + exported.rowCount() + " outbound row(s) to "
                    + outboundRemotePath + " and processed " + importedRows + " inbound row(s).");
            updateSyncOutcome(ds, actorUserId, profile.id(), ranAt, "ok", msg);
            return new SftpSyncRunResult(
                    profile.id(), profile.profileKey(), "ok", exported.rowCount(), importedRows, msg, ranAt);
        } catch (RuntimeException ex) {
            String msg = sanitizeStatusMessage("SFTP sync failed: " + ex.getMessage());
            updateSyncOutcome(ds, actorUserId, profile.id(), ranAt, "failed", msg);
            return new SftpSyncRunResult(
                    profile.id(), profile.profileKey(), "failed", exported.rowCount(), importedRows, msg, ranAt);
        }
    }

    // ---- 3. Webhook HMAC-SHA256 Verification & RFID Ridership Scan Ingestion ---------------------------

    /**
     * Verifies a replay-protected contractor ridership webhook signature using {@code X-Hydrogen-Timestamp}
     * (within {@code ±300s}) included in the HMAC-SHA256 input ({@code "<timestamp>." + rawBody}) and
     * constant-time {@link MessageDigest#isEqual(byte[], byte[])}.
     */
    public boolean verifyWebhookSignature(
            DataSource ds, String profileKey, String timestampHeader, byte[] rawBody, String signatureHeader) {
        if (timestampHeader == null || timestampHeader.isBlank() || rawBody == null) {
            return false;
        }
        String trimmedTs = timestampHeader.trim();
        Optional<Instant> parsedTs = parseWebhookTimestamp(trimmedTs);
        if (parsedTs.isEmpty()) {
            return false;
        }
        long driftSeconds = Math.abs(ChronoUnit.SECONDS.between(parsedTs.get(), clock.instant()));
        if (driftSeconds > WEBHOOK_TIMESTAMP_TOLERANCE_SECONDS) {
            return false;
        }
        byte[] prefix = (trimmedTs + ".").getBytes(StandardCharsets.UTF_8);
        byte[] signedPayload = new byte[prefix.length + rawBody.length];
        System.arraycopy(prefix, 0, signedPayload, 0, prefix.length);
        System.arraycopy(rawBody, 0, signedPayload, prefix.length, rawBody.length);
        return verifyWebhookSignature(ds, profileKey, signedPayload, signatureHeader);
    }

    private static Optional<Instant> parseWebhookTimestamp(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            long val = Long.parseLong(raw);
            return Optional.of(Math.abs(val) >= 100_000_000_000L
                    ? Instant.ofEpochMilli(val)
                    : Instant.ofEpochSecond(val));
        } catch (NumberFormatException ignored) {
            try {
                return Optional.of(Instant.parse(raw));
            } catch (DateTimeParseException ignored2) {
                try {
                    return Optional.of(OffsetDateTime.parse(raw).toInstant());
                } catch (DateTimeParseException ignored3) {
                    return Optional.empty();
                }
            }
        }
    }

    /**
     * Verifies an inbound contractor ridership webhook signature using HMAC-SHA256 and constant-time
     * {@link MessageDigest#isEqual(byte[], byte[])}. Accepts raw hex, {@code sha256=<hex>}, or Base64 digests.
     */
    public boolean verifyWebhookSignature(
            DataSource ds, String profileKey, byte[] rawBody, String signatureHeader) {
        if (ds == null || profileKey == null || profileKey.isBlank()
                || rawBody == null || signatureHeader == null || signatureHeader.isBlank()) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasV052ProfileColumns(jdbc)) {
            return false;
        }
        Optional<RawProfileRow> profileOpt = loadProfileByKey(jdbc, profileKey);
        if (profileOpt.isEmpty()) {
            return false;
        }
        RawProfileRow profile = profileOpt.get();
        if (profile.webhookSecretCiphertext() == null || profile.webhookSecretCiphertext().isBlank()) {
            return false;
        }
        String slug = resolveDistrictSlug(jdbc);
        String secret;
        try {
            secret = decryptValue(
                    profile.webhookSecretCiphertext(), slug, CRYPTO_PURPOSE_WEBHOOK,
                    webhookAadContext(slug, profile.id()));
        } catch (RuntimeException ex) {
            log.warn("Failed to decrypt webhook HMAC secret for profile {}", profile.profileKey());
            return false;
        }
        if (secret == null || secret.isBlank()) {
            return false;
        }

        byte[] expectedDigest = hmacSha256(secret.getBytes(StandardCharsets.UTF_8), rawBody);
        String normalizedHeader = stripSignaturePrefix(signatureHeader.trim());
        if (normalizedHeader.isEmpty()) {
            return false;
        }

        // Try hex-encoded signature first (most common: X-Hub-Signature-256: sha256=<64 hex chars>).
        if (normalizedHeader.length() == 64 && normalizedHeader.matches("^[0-9a-fA-F]{64}$")) {
            byte[] providedDigest = HexFormat.of().parseHex(normalizedHeader);
            return MessageDigest.isEqual(expectedDigest, providedDigest);
        }

        // Also support Base64-encoded 32-byte HMAC digest.
        try {
            byte[] providedBase64 = Base64.getDecoder().decode(normalizedHeader);
            if (providedBase64.length == expectedDigest.length) {
                return MessageDigest.isEqual(expectedDigest, providedBase64);
            }
        } catch (IllegalArgumentException ignored) {
            // Fall through to false.
        }
        return false;
    }

    /**
     * Ingests a real-time RFID bus-boarding or exit scan (Zonar Z-Pass / Tyler Drive / FirstView) into
     * append-only {@code dbo.transport_ridership_scans}. Deduplicates idempotently on
     * {@code (source_vendor, external_event_id)} and returns {@link Optional#empty()} if no student matches.
     */
    public Optional<RidershipScanRecord> ingestRidershipScan(
            DataSource ds, String profileKey, IngestRidershipScanRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasRidershipScansTable(jdbc)) {
            return Optional.empty();
        }

        Optional<RawProfileRow> profileOpt = (profileKey != null && !profileKey.isBlank() && hasV052ProfileColumns(jdbc))
                ? loadProfileByKey(jdbc, profileKey)
                : Optional.empty();
        Long profileId = profileOpt.map(RawProfileRow::id).orElse(null);

        Optional<MatchedStudent> studentOpt = findStudentForScan(jdbc, req.studentLocalId(), req.studentStateId());
        if (studentOpt.isEmpty()) {
            return Optional.empty();
        }
        MatchedStudent student = studentOpt.get();

        String eventType = normalizeScanEventType(req.eventType());
        String legType = normalizeScanLegType(req.legType());
        String sourceVendor = normalizeSourceVendor(
                req.sourceVendor(), profileOpt.map(RawProfileRow::vendorType).orElse(null));
        String externalEventId = trimToNull(req.externalEventId(), 120);
        if (externalEventId == null) {
            throw new IllegalArgumentException("externalEventId is required for idempotent ridership scan ingestion.");
        }
        String busNumber = trimToNull(req.busNumber(), 32);
        String routeCode = trimToNull(req.routeCode(), 40);
        String stopDesc = trimToNull(req.stopDescription(), 200);
        Instant scannedAt = req.scannedAt() != null ? req.scannedAt() : clock.instant();
        Long routeId = resolveRouteIdForScan(jdbc, routeCode, busNumber, legType);

        // Idempotent pre-check on (source_vendor, external_event_id).
        if (externalEventId != null) {
            Optional<RidershipScanRecord> existing = findScanByExternalId(jdbc, sourceVendor, externalEventId);
            if (existing.isPresent()) {
                return existing;
            }
        }

        LocalDateTime scannedUtc = LocalDateTime.ofInstant(scannedAt, ZoneOffset.UTC);
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.transport_ridership_scans (
                            profile_id, student_id, school_id, route_id, event_type, leg_type,
                            bus_number, route_code, stop_description, source_vendor,
                            external_event_id, scanned_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
            setNullableLong(ps, 1, profileId);
            ps.setLong(2, student.studentId());
            setNullableLong(ps, 3, student.schoolId());
            setNullableLong(ps, 4, routeId);
            ps.setString(5, eventType);
            ps.setString(6, legType);
            setNullableString(ps, 7, busNumber);
            setNullableString(ps, 8, routeCode);
            setNullableString(ps, 9, stopDesc);
            ps.setString(10, sourceVendor);
            setNullableString(ps, 11, externalEventId);
            ps.setTimestamp(12, Timestamp.valueOf(scannedUtc));
            long insertedId = readInsertedId(ps);
            return findScanById(jdbc, insertedId);
        } catch (SQLException ex) {
            if (externalEventId != null && isUniqueConstraintViolation(ex)) {
                return findScanByExternalId(jdbc, sourceVendor, externalEventId);
            }
            throw new IllegalStateException("Failed to ingest ridership scan event", ex);
        }
    }

    /**
     * Batched lookup returning today's latest RFID boarding/exit scan per student (in district timezone)
     * for the Daily Dismissal board and Parent Portal. Degrades gracefully to {@link Map#of()} on pre-V052.
     */
    public Map<Long, RidershipScanRecord> latestScansTodayByStudent(DataSource ds, Collection<Long> studentIds) {
        Objects.requireNonNull(ds, "ds");
        if (studentIds == null || studentIds.isEmpty()) {
            return Map.of();
        }
        LinkedHashSet<Long> uniqueIds = new LinkedHashSet<>();
        for (Long id : studentIds) {
            if (id != null && id > 0) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return Map.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasRidershipScansTable(jdbc)) {
            return Map.of();
        }

        LocalDate todayLocal = LocalDate.now(clock.withZone(districtZone));
        Instant dayStartUtc = todayLocal.atStartOfDay(districtZone).toInstant();
        Instant dayEndUtc = todayLocal.plusDays(1).atStartOfDay(districtZone).toInstant();
        Timestamp startTs = Timestamp.valueOf(LocalDateTime.ofInstant(dayStartUtc, ZoneOffset.UTC));
        Timestamp endTs = Timestamp.valueOf(LocalDateTime.ofInstant(dayEndUtc, ZoneOffset.UTC));

        Map<Long, RidershipScanRecord> result = new LinkedHashMap<>();
        List<Long> idList = new ArrayList<>(uniqueIds);
        for (int offset = 0; offset < idList.size(); offset += BATCH_CHUNK_SIZE) {
            List<Long> chunk = idList.subList(offset, Math.min(offset + BATCH_CHUNK_SIZE, idList.size()));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            List<Object> params = new ArrayList<>(chunk.size() + 2);
            params.addAll(chunk);
            params.add(startTs);
            params.add(endTs);

            String sql = """
                    WITH ranked AS (
                        SELECT s.id, s.profile_id, s.student_id, st.last_name, st.first_name,
                               s.school_id, s.route_id, s.event_type, s.leg_type,
                               s.bus_number, s.route_code, s.stop_description,
                               s.source_vendor, s.external_event_id, s.scanned_at, s.received_at,
                               ROW_NUMBER() OVER (
                                   PARTITION BY s.student_id
                                   ORDER BY s.scanned_at DESC, s.id DESC
                               ) AS rn
                        FROM dbo.transport_ridership_scans AS s
                        JOIN dbo.students AS st ON st.id = s.student_id
                        WHERE s.student_id IN (""" + placeholders + """
                    )
                          AND s.scanned_at >= ?
                          AND s.scanned_at < ?
                    )
                    SELECT id, profile_id, student_id, last_name, first_name, school_id, route_id,
                           event_type, leg_type, bus_number, route_code, stop_description,
                           source_vendor, external_event_id, scanned_at, received_at
                    FROM ranked
                    WHERE rn = 1
                    """;
            try {
                List<RidershipScanRecord> rows = jdbc.sql(sql)
                        .params(params)
                        .query(TransportSftpSyncService::mapScanRecord)
                        .list();
                for (RidershipScanRecord rec : rows) {
                    result.put(rec.studentId(), rec);
                }
            } catch (DataAccessException ex) {
                if (isMissingObjectOrColumn(ex)) {
                    return Map.of();
                }
                throw ex;
            }
        }
        return Collections.unmodifiableMap(result);
    }

    // ---- Encryption & AAD Helpers ----------------------------------------------------------------------

    public static String sftpAadContext(String districtSlug, long profileId) {
        return normalizeSlug(districtSlug) + "|transport_sync_profiles|" + profileId + "|sftp";
    }

    public static String webhookAadContext(String districtSlug, long profileId) {
        return normalizeSlug(districtSlug) + "|transport_sync_profiles|" + profileId + "|webhook";
    }

    private String encryptValue(String districtSlug, String purpose, String aadContext, String plaintext) {
        String cacheKey = districtSlug + "|" + purpose;
        WrappedDek dek = dekCache.compute(cacheKey, (k, existing) -> {
            if (existing == null || cipher.needsRewrap(existing)) {
                return cipher.generateDek(districtSlug, purpose);
            }
            return existing;
        });
        byte[] ct = cipher.encrypt(dek, plaintext.getBytes(StandardCharsets.UTF_8), aadContext);
        ObjectNode node = JSON.createObjectNode();
        node.put("v", ENVELOPE_SCHEMA_VERSION);
        node.put("dek", dek.encode());
        node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(ct));
        return JSON.writeValueAsString(node);
    }

    private String decryptValue(String envelopeJson, String expectedSlug, String expectedPurpose, String expectedAad) {
        if (envelopeJson == null || envelopeJson.isBlank()) {
            throw new EnvelopeCryptoException("Encrypted sync setting is empty.");
        }
        JsonNode root;
        try {
            root = JSON.readTree(envelopeJson);
        } catch (RuntimeException ex) {
            throw new EnvelopeCryptoException("Encrypted sync setting envelope is malformed.", ex);
        }
        if (root == null || root.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
            throw new EnvelopeCryptoException("Unsupported sync setting envelope version.");
        }
        WrappedDek dek = WrappedDek.decode(root.path("dek").asString(""));
        if (!dek.districtSlug().equals(expectedSlug) || !expectedPurpose.equals(dek.purpose())) {
            throw new EnvelopeCryptoException("Sync setting envelope binding mismatch.");
        }
        byte[] ct = Base64.getUrlDecoder().decode(root.path("ct").asString(""));
        byte[] plain = cipher.decrypt(dek, ct, expectedAad);
        return new String(plain, StandardCharsets.UTF_8);
    }

    private StoredSftpPayload decryptSftpPayloadSafely(String ciphertext, String slug, long profileId) {
        if (ciphertext == null || ciphertext.isBlank()) {
            return null;
        }
        try {
            String json = decryptValue(ciphertext, slug, CRYPTO_PURPOSE_SFTP, sftpAadContext(slug, profileId));
            return JSON.readValue(json, StoredSftpPayload.class);
        } catch (RuntimeException ex) {
            log.warn("Unable to decrypt stored SFTP settings for profile {}: {}", profileId, ex.getClass().getSimpleName());
            return null;
        }
    }

    // ---- SQL & Mapping Helpers -------------------------------------------------------------------------

    private record StoredSftpPayload(
            String host,
            int port,
            String username,
            String password,
            String privateKeyPem,
            String outboundPath,
            String inboundPath,
            String hostKeyFingerprint) {

        SftpCredentials toCredentials() {
            return new SftpCredentials(
                    safeStr(host),
                    port > 0 ? port : DEFAULT_SFTP_PORT,
                    safeStr(username),
                    password,
                    privateKeyPem,
                    safeStr(outboundPath),
                    safeStr(inboundPath),
                    safeStr(hostKeyFingerprint));
        }
    }

    private record RawProfileRow(
            long id,
            String profileKey,
            String displayName,
            String vendorType,
            String contractorBrand,
            boolean sftpEnabled,
            String scheduleCron,
            boolean autoCommitScheduledImport,
            String transportSettingsCiphertext,
            String webhookSecretCiphertext,
            Instant lastSftpSyncAt,
            String lastSftpStatus,
            String lastSftpMessage) {}

    private record MatchedStudent(long studentId, Long schoolId, String displayName) {}

    private ContractorSftpConfigView toConfigView(RawProfileRow row, String slug) {
        StoredSftpPayload payload = decryptSftpPayloadSafely(row.transportSettingsCiphertext(), slug, row.id());
        String host = payload != null ? safeStr(payload.host()) : "";
        int port = (payload != null && payload.port() > 0) ? payload.port() : DEFAULT_SFTP_PORT;
        String username = payload != null ? safeStr(payload.username()) : "";
        String outboundPath = payload != null ? safeStr(payload.outboundPath()) : "";
        String inboundPath = payload != null ? safeStr(payload.inboundPath()) : "";
        String fingerprint = payload != null ? safeStr(payload.hostKeyFingerprint()) : "";
        boolean hasPassword = payload != null && payload.password() != null && !payload.password().isBlank();
        boolean hasPrivateKey = payload != null && payload.privateKeyPem() != null && !payload.privateKeyPem().isBlank();
        boolean hasWebhookSecret = row.webhookSecretCiphertext() != null && !row.webhookSecretCiphertext().isBlank();

        return new ContractorSftpConfigView(
                row.id(),
                row.profileKey(),
                row.displayName(),
                row.vendorType(),
                safeStr(row.contractorBrand()),
                row.sftpEnabled(),
                safeStr(row.scheduleCron()),
                row.autoCommitScheduledImport(),
                host,
                port,
                username,
                outboundPath,
                inboundPath,
                fingerprint,
                hasPassword,
                hasPrivateKey,
                hasWebhookSecret,
                row.lastSftpSyncAt(),
                safeStr(row.lastSftpStatus()),
                safeStr(row.lastSftpMessage()));
    }

    private List<RawProfileRow> loadAllActiveProfiles(JdbcClient jdbc, boolean v052) {
        if (!v052) {
            return jdbc.sql("""
                            SELECT id, profile_key, display_name, vendor_type,
                                   schedule_cron, auto_commit_scheduled_import, transport_settings_ciphertext
                            FROM dbo.transport_sync_profiles
                            WHERE active = 1
                            ORDER BY id ASC
                            """)
                    .query((rs, n) -> new RawProfileRow(
                            rs.getLong("id"), rs.getString("profile_key"), rs.getString("display_name"),
                            rs.getString("vendor_type"), null, false,
                            rs.getString("schedule_cron"), rs.getBoolean("auto_commit_scheduled_import"),
                            rs.getString("transport_settings_ciphertext"), null, null, null, null))
                    .list();
        }
        return jdbc.sql("""
                        SELECT id, profile_key, display_name, vendor_type, contractor_brand,
                               sftp_enabled, schedule_cron, auto_commit_scheduled_import,
                               transport_settings_ciphertext, webhook_secret_ciphertext,
                               last_sftp_sync_at, last_sftp_status, last_sftp_message
                        FROM dbo.transport_sync_profiles
                        WHERE active = 1
                        ORDER BY id ASC
                        """)
                .query(TransportSftpSyncService::mapProfileRow)
                .list();
    }

    private List<RawProfileRow> loadEnabledSftpProfiles(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT id, profile_key, display_name, vendor_type, contractor_brand,
                               sftp_enabled, schedule_cron, auto_commit_scheduled_import,
                               transport_settings_ciphertext, webhook_secret_ciphertext,
                               last_sftp_sync_at, last_sftp_status, last_sftp_message
                        FROM dbo.transport_sync_profiles
                        WHERE active = 1 AND sftp_enabled = 1
                        ORDER BY id ASC
                        """)
                .query(TransportSftpSyncService::mapProfileRow)
                .list();
    }

    private Optional<RawProfileRow> loadProfileById(JdbcClient jdbc, long profileId, boolean v052) {
        if (!v052) {
            return Optional.empty();
        }
        return jdbc.sql("""
                        SELECT id, profile_key, display_name, vendor_type, contractor_brand,
                               sftp_enabled, schedule_cron, auto_commit_scheduled_import,
                               transport_settings_ciphertext, webhook_secret_ciphertext,
                               last_sftp_sync_at, last_sftp_status, last_sftp_message
                        FROM dbo.transport_sync_profiles
                        WHERE id = ?
                        """)
                .param(profileId)
                .query(TransportSftpSyncService::mapProfileRow)
                .optional();
    }

    private Optional<RawProfileRow> loadProfileByKey(JdbcClient jdbc, String profileKey) {
        String trimmed = profileKey.trim();
        return jdbc.sql("""
                        SELECT TOP (1) id, profile_key, display_name, vendor_type, contractor_brand,
                               sftp_enabled, schedule_cron, auto_commit_scheduled_import,
                               transport_settings_ciphertext, webhook_secret_ciphertext,
                               last_sftp_sync_at, last_sftp_status, last_sftp_message
                        FROM dbo.transport_sync_profiles
                        WHERE profile_key = ? OR vendor_type = ?
                        ORDER BY CASE WHEN profile_key = ? THEN 0 ELSE 1 END, id ASC
                        """)
                .params(trimmed, TransportationVendorCodec.normalizeVendorType(trimmed), trimmed)
                .query(TransportSftpSyncService::mapProfileRow)
                .optional();
    }

    private static RawProfileRow mapProfileRow(ResultSet rs, int rowNum) throws SQLException {
        return new RawProfileRow(
                rs.getLong("id"),
                rs.getString("profile_key"),
                rs.getString("display_name"),
                rs.getString("vendor_type"),
                rs.getString("contractor_brand"),
                rs.getBoolean("sftp_enabled"),
                rs.getString("schedule_cron"),
                rs.getBoolean("auto_commit_scheduled_import"),
                rs.getString("transport_settings_ciphertext"),
                rs.getString("webhook_secret_ciphertext"),
                readUtcInstant(rs, "last_sftp_sync_at"),
                rs.getString("last_sftp_status"),
                rs.getString("last_sftp_message"));
    }

    private void updateSyncOutcome(
            DataSource ds, Long actorUserId, long profileId, Instant ranAt, String status, String message) {
        String validStatus = VALID_SFTP_STATUSES.contains(status) ? status : "failed";
        String cleanMsg = trimToNull(message, 400);
        Timestamp ts = Timestamp.valueOf(LocalDateTime.ofInstant(ranAt, ZoneOffset.UTC));
        try {
            if (actorUserId != null && actorUserId > 0) {
                new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    writeSyncOutcome(conn, profileId, ts, validStatus, cleanMsg);
                    return null;
                });
            } else {
                try (Connection conn = ds.getConnection()) {
                    writeSyncOutcome(conn, profileId, ts, validStatus, cleanMsg);
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record SFTP sync status", ex);
        }
    }

    private static void writeSyncOutcome(
            Connection conn, long profileId, Timestamp ranAt, String status, String message) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.transport_sync_profiles
                SET last_sftp_sync_at = ?,
                    last_sftp_status = ?,
                    last_sftp_message = ?,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            ps.setTimestamp(1, ranAt);
            ps.setString(2, status);
            setNullableString(ps, 3, message);
            ps.setLong(4, profileId);
            ps.executeUpdate();
        }
    }

    private Optional<MatchedStudent> findStudentForScan(
            JdbcClient jdbc, String localId, String stateId) {
        String ext = localId == null ? "" : localId.trim();
        String sid = stateId == null ? "" : stateId.trim();
        if (ext.isEmpty() && sid.isEmpty()) {
            return Optional.empty();
        }
        return jdbc.sql("""
                        SELECT TOP (1) id, school_id, last_name, first_name
                        FROM dbo.students
                        WHERE status = N'active'
                          AND (
                              (? <> N'' AND sis_id = ?)
                              OR (? <> N'' AND (state_student_id = ? OR uic = ?))
                          )
                        ORDER BY id ASC
                        """)
                .params(ext, ext, sid, sid, sid)
                .query((rs, n) -> {
                    long sc = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : sc;
                    return new MatchedStudent(
                            rs.getLong("id"), schoolId,
                            rs.getString("last_name") + ", " + rs.getString("first_name"));
                })
                .optional();
    }

    private Long resolveRouteIdForScan(JdbcClient jdbc, String routeCode, String busNumber, String legType) {
        if ((routeCode == null || routeCode.isBlank()) && (busNumber == null || busNumber.isBlank())) {
            return null;
        }
        String rc = routeCode == null ? "" : routeCode.trim();
        String bn = busNumber == null ? "" : busNumber.trim();
        String routeLeg = "shuttle".equals(legType) ? "midday_shuttle" : legType;
        return jdbc.sql("""
                        SELECT TOP (1) tr.id
                        FROM dbo.transport_routes AS tr
                        JOIN dbo.school_years AS sy ON sy.id = tr.school_year_id
                        WHERE tr.active = 1
                          AND ((? <> N'' AND tr.route_code = ?) OR (? <> N'' AND tr.bus_number = ?))
                        ORDER BY sy.is_current DESC,
                                 CASE WHEN tr.leg_type = ? THEN 0 ELSE 1 END,
                                 tr.id DESC
                        """)
                .params(rc, rc, bn, bn, routeLeg)
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    private Optional<RidershipScanRecord> findScanById(JdbcClient jdbc, long scanId) {
        return jdbc.sql("""
                        SELECT s.id, s.profile_id, s.student_id, st.last_name, st.first_name,
                               s.school_id, s.route_id, s.event_type, s.leg_type,
                               s.bus_number, s.route_code, s.stop_description,
                               s.source_vendor, s.external_event_id, s.scanned_at, s.received_at
                        FROM dbo.transport_ridership_scans AS s
                        JOIN dbo.students AS st ON st.id = s.student_id
                        WHERE s.id = ?
                        """)
                .param(scanId)
                .query(TransportSftpSyncService::mapScanRecord)
                .optional();
    }

    private Optional<RidershipScanRecord> findScanByExternalId(
            JdbcClient jdbc, String sourceVendor, String externalEventId) {
        return jdbc.sql("""
                        SELECT TOP (1) s.id, s.profile_id, s.student_id, st.last_name, st.first_name,
                               s.school_id, s.route_id, s.event_type, s.leg_type,
                               s.bus_number, s.route_code, s.stop_description,
                               s.source_vendor, s.external_event_id, s.scanned_at, s.received_at
                        FROM dbo.transport_ridership_scans AS s
                        JOIN dbo.students AS st ON st.id = s.student_id
                        WHERE s.source_vendor = ? AND s.external_event_id = ?
                        """)
                .params(sourceVendor, externalEventId)
                .query(TransportSftpSyncService::mapScanRecord)
                .optional();
    }

    private static RidershipScanRecord mapScanRecord(ResultSet rs, int rowNum) throws SQLException {
        long pVal = rs.getLong("profile_id");
        Long profileId = rs.wasNull() ? null : pVal;
        long scVal = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : scVal;
        long rVal = rs.getLong("route_id");
        Long routeId = rs.wasNull() ? null : rVal;
        return new RidershipScanRecord(
                rs.getLong("id"),
                profileId,
                rs.getLong("student_id"),
                rs.getString("last_name") + ", " + rs.getString("first_name"),
                schoolId,
                routeId,
                rs.getString("event_type"),
                rs.getString("leg_type"),
                safeStr(rs.getString("bus_number")),
                safeStr(rs.getString("route_code")),
                safeStr(rs.getString("stop_description")),
                rs.getString("source_vendor"),
                safeStr(rs.getString("external_event_id")),
                readUtcInstant(rs, "scanned_at"),
                readUtcInstant(rs, "received_at"));
    }

    private static boolean hasV052ProfileColumns(JdbcClient jdbc) {
        Integer present = jdbc.sql("""
                        SELECT CASE
                            WHEN COL_LENGTH(N'dbo.transport_sync_profiles', N'sftp_enabled') IS NOT NULL
                             AND COL_LENGTH(N'dbo.transport_sync_profiles', N'webhook_secret_ciphertext') IS NOT NULL
                            THEN 1 ELSE 0
                        END
                        """)
                .query(Integer.class)
                .optional()
                .orElse(0);
        return present != null && present == 1;
    }

    private static boolean hasRidershipScansTable(JdbcClient jdbc) {
        Integer present = jdbc.sql("""
                        SELECT CASE
                            WHEN OBJECT_ID(N'dbo.transport_ridership_scans', N'U') IS NOT NULL
                            THEN 1 ELSE 0
                        END
                        """)
                .query(Integer.class)
                .optional()
                .orElse(0);
        return present != null && present == 1;
    }

    private static String resolveDistrictSlug(JdbcClient jdbc) {
        Optional<String> dbSlug = jdbc.sql("SELECT TOP (1) slug FROM dbo.districts ORDER BY id ASC")
                .query(String.class)
                .optional()
                .filter(s -> s != null && !s.isBlank());
        if (dbSlug.isPresent()) {
            return normalizeSlug(dbSlug.get());
        }
        return normalizeSlug(TenantContext.current().map(TenantDescriptor::slug).orElse("default"));
    }

    private static DistrictEnvelopeCipher buildCipher(
            Environment environment, ObjectProvider<KeyRing> customKeyRing) {
        KeyRing provided = customKeyRing != null ? customKeyRing.getIfAvailable() : null;
        if (provided != null) {
            return new DistrictEnvelopeCipher(provided);
        }
        String version = environment.getProperty(
                PROP_SFTP_KEK_VERSION,
                environment.getProperty(TransportationDomainConfig.PROP_KEK_VERSION, TransportationDomainConfig.DEFAULT_KEK_VERSION))
                .trim();

        for (String prop : List.of(
                PROP_SFTP_KEK,
                TransportationDomainConfig.PROP_KEK,
                "hydrogen.auth.secret-key",
                "hydrogen.sped.clinical-notes.kek")) {
            String rawBase64 = environment.getProperty(prop, "");
            if (rawBase64 != null && !rawBase64.isBlank()) {
                byte[] raw = Base64.getDecoder().decode(rawBase64.trim());
                try {
                    return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, raw)));
                } finally {
                    KeyMaterialZeroizer.wipe(raw);
                }
            }
        }
        if (environment.acceptsProfiles(Profiles.of("conformance", "test"))) {
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            KeyEncryptionKey locked = KeyEncryptionKey.generate(version);
            locked.destroy();
            return new DistrictEnvelopeCipher(KeyRing.of(locked));
        }
        throw new IllegalStateException(
                "Missing " + PROP_SFTP_KEK + " (or " + TransportationDomainConfig.PROP_KEK
                        + "): configure a base64-encoded 32-byte AES-256 KEK for contractor SFTP credential encryption.");
    }

    private static boolean isFirstRunSetup(Environment environment) {
        if (!environment.getProperty("hydrogen.setup.enabled", Boolean.class, false)) {
            return false;
        }
        String tenancyMode = environment.getProperty("hydrogen.tenancy.mode", "");
        if (tenancyMode != null && !tenancyMode.isBlank()) {
            return false;
        }
        String configuredTokenFile = environment.getProperty("hydrogen.setup.token-file", "");
        Path tokenFile;
        if (configuredTokenFile != null && !configuredTokenFile.isBlank()) {
            tokenFile = Path.of(configuredTokenFile.trim()).toAbsolutePath();
        } else if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win")) {
            tokenFile = Path.of("C:\\ProgramData\\HydrogenSIS\\setup-token.txt").toAbsolutePath();
        } else {
            tokenFile = Path.of(System.getProperty("java.io.tmpdir"), "hydrogen-setup", "setup-token.txt").toAbsolutePath();
        }
        return !Files.exists(tokenFile.resolveSibling("setup.lock"));
    }

    private static byte[] hmacSha256(byte[] key, byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(payload);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String stripSignaturePrefix(String header) {
        String lower = header.toLowerCase(Locale.ROOT);
        if (lower.startsWith("sha256=")) {
            return header.substring("sha256=".length()).trim();
        }
        if (lower.startsWith("hmac-sha256=")) {
            return header.substring("hmac-sha256=".length()).trim();
        }
        return header;
    }

    private static String normalizeBrand(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_CONTRACTOR_BRANDS.contains(clean)) {
            throw new IllegalArgumentException("Unsupported contractor brand: " + raw);
        }
        return clean;
    }

    private static String normalizeSftpStatus(String raw, boolean ok) {
        if (raw != null && !raw.isBlank()) {
            String clean = raw.trim().toLowerCase(Locale.ROOT);
            if (VALID_SFTP_STATUSES.contains(clean)) {
                return clean;
            }
        }
        return ok ? "ok" : "failed";
    }

    private static String normalizeScanEventType(String raw) {
        if (raw == null || raw.isBlank()) {
            return "boarded";
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.contains("exit") || clean.equals("off") || clean.equals("out")
                || clean.contains("alight") || clean.equals("scan_off") || clean.equals("dropoff")) {
            return "exited";
        }
        return "boarded";
    }

    private static String normalizeScanLegType(String raw) {
        if (raw == null || raw.isBlank()) {
            return "am";
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.contains("shuttle") || clean.contains("midday") || clean.contains("late")) {
            return "shuttle";
        }
        if (clean.equals("pm") || clean.contains("afternoon") || clean.contains("dismissal")) {
            return "pm";
        }
        return "am";
    }

    private static String normalizeSourceVendor(String raw, String fallbackVendorType) {
        String candidate = (raw != null && !raw.isBlank()) ? raw : fallbackVendorType;
        if (candidate == null || candidate.isBlank()) {
            return "generic";
        }
        String clean = candidate.trim().toLowerCase(Locale.ROOT);
        if (clean.contains("zonar") || clean.contains("zpass")) return "zonar";
        if (clean.contains("tyler") || clean.contains("traversa")) return "tyler_drive";
        if (clean.contains("firstview") || clean.contains("first_student")) return "firstview";
        if (clean.contains("durham") || clean.contains("edulog")) return "durham";
        if (clean.contains("trinity") || clean.contains("transfinder")) return "trinity";
        return "generic";
    }

    private static String joinRemotePath(String dir, String fileName) {
        String base = (dir == null || dir.isBlank()) ? "/outbound" : dir.trim();
        if (base.endsWith("/")) {
            return base + fileName;
        }
        return base + "/" + fileName;
    }

    private static String sanitizeStatusMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Completed.";
        }
        String clean = raw.replaceAll("[\\r\\n\\u0000-\\u001F]+", " ").trim();
        return truncate(clean, 400);
    }

    private static Instant readUtcInstant(ResultSet rs, String col) throws SQLException {
        Timestamp ts = rs.getTimestamp(col);
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sqlEx) {
                int code = sqlEx.getErrorCode();
                if (code == SQL_UNIQUE_INDEX_VIOLATION || code == SQL_UNIQUE_KEY_VIOLATION) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isMissingObjectOrColumn(DataAccessException ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sqlEx) {
                int code = sqlEx.getErrorCode();
                if (code == SQL_INVALID_OBJECT_NAME || code == SQL_INVALID_COLUMN_NAME) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String normalizeSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            return "default";
        }
        return slug.trim().toLowerCase(Locale.ROOT);
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String trimToNull(String s, int max) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, v);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, v);
        }
    }
}
