package org.hydrogen.webhooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.hydrogen.webhooks.delivery.DeliveryAttemptResult;
import org.hydrogen.webhooks.delivery.DeliveryAttemptResult.ErrorCode;
import org.hydrogen.webhooks.delivery.DnsResolver;
import org.hydrogen.webhooks.delivery.HttpWebhookDispatcher;
import org.hydrogen.webhooks.delivery.OutboundWebhook;
import org.hydrogen.webhooks.delivery.RetryBackoffPolicy;
import org.hydrogen.webhooks.delivery.RetryBackoffPolicy.Action;
import org.hydrogen.webhooks.delivery.SigningSecret;
import org.hydrogen.webhooks.delivery.TestEgressPolicies;
import org.hydrogen.webhooks.delivery.ValidatedTarget;
import org.hydrogen.webhooks.delivery.WebhookEgressPolicy;
import org.hydrogen.webhooks.delivery.WebhookSigner;
import org.hydrogen.webhooks.delivery.WebhookSigner.Verification;
import org.hydrogen.webhooks.delivery.WebhookUrlGuard;
import org.hydrogen.webhooks.delivery.WebhookUrlRejectedException;
import org.hydrogen.webhooks.delivery.WebhookUrlRejectedException.Reason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class WebhookSsrfAndSigningTest {

    private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final SigningSecret SECRET = SigningSecret.of("whsec_unit-test-secret-0123456789abcdef");

    private static InetAddress ip(String literal) {
        return InetAddress.ofLiteral(literal);
    }

    /** Hostile and benign DNS answers; unknown names fail like NXDOMAIN. Never touches the network. */
    private static final DnsResolver FAKE_DNS = host -> switch (host) {
        case "hooks.example.com" -> new InetAddress[] {ip("93.184.216.34")};
        case "dual.example.com" -> new InetAddress[] {ip("93.184.216.34"), ip("2606:4700:4700::1111")};
        case "rebind.attacker.example" -> new InetAddress[] {ip("127.0.0.1")};
        case "metadata.attacker.example" -> new InetAddress[] {ip("169.254.169.254")};
        case "private.attacker.example" -> new InetAddress[] {ip("10.1.2.3")};
        case "mixed.attacker.example" -> new InetAddress[] {ip("93.184.216.34"), ip("10.0.0.5")};
        case "mixed-last.attacker.example" -> new InetAddress[] {ip("10.0.0.5"), ip("93.184.216.34")};
        case "v6rebind.attacker.example" -> new InetAddress[] {ip("::1")};
        case "v6mapped.attacker.example" -> new InetAddress[] {ip("::ffff:169.254.169.254")};
        case "ula.attacker.example" -> new InetAddress[] {ip("fd00::1")};
        case "127.0.0.1.nip.io" -> new InetAddress[] {ip("127.0.0.1")};
        case "localhost.attacker.example" -> new InetAddress[] {ip("127.0.0.1"), ip("::1")};
        case "empty.attacker.example" -> new InetAddress[0];
        case "throws.attacker.example" -> throw new IllegalStateException("resolver exploded");
        default -> throw new UnknownHostException(host);
    };

    private static WebhookUrlGuard productionGuard() {
        return new WebhookUrlGuard(WebhookEgressPolicy.production(), FAKE_DNS);
    }

    @Nested
    class SsrfGuard {

        static Stream<Arguments> hostileUrls() {
            return Stream.of(
                    // IPv4 literals
                    hostile("https://127.0.0.1/hook", Reason.BLOCKED_ADDRESS),
                    hostile("https://127.0.0.1:443/hook", Reason.BLOCKED_ADDRESS),
                    hostile("HTTPS://127.255.255.254/hook", Reason.BLOCKED_ADDRESS),
                    hostile("https://169.254.169.254/latest/meta-data/iam/security-credentials/", Reason.BLOCKED_ADDRESS),
                    hostile("https://10.0.0.1/", Reason.BLOCKED_ADDRESS),
                    hostile("https://172.16.0.1/", Reason.BLOCKED_ADDRESS),
                    hostile("https://172.31.255.255/", Reason.BLOCKED_ADDRESS),
                    hostile("https://192.168.1.1/", Reason.BLOCKED_ADDRESS),
                    hostile("https://100.64.0.1/", Reason.BLOCKED_ADDRESS),
                    hostile("https://100.127.255.255/", Reason.BLOCKED_ADDRESS),
                    hostile("https://0.0.0.0/", Reason.BLOCKED_ADDRESS),
                    hostile("https://224.0.0.1/", Reason.BLOCKED_ADDRESS),
                    hostile("https://255.255.255.255/", Reason.BLOCKED_ADDRESS),
                    hostile("https://198.18.0.1/", Reason.BLOCKED_ADDRESS),
                    // IPv6 literals, including embedded IPv4
                    hostile("https://[::1]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[::1]:443/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[::]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[fe80::1]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[fc00::1]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[fd12:3456:789a::1]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[ff02::1]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[::ffff:169.254.169.254]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[::ffff:127.0.0.1]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[::ffff:10.0.0.1]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[::ffff:7f00:1]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[64:ff9b::7f00:1]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[64:ff9b::a9fe:a9fe]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[2002:7f00:1::]/", Reason.BLOCKED_ADDRESS),
                    hostile("https://[2001:db8::1]/", Reason.BLOCKED_ADDRESS),
                    // Obfuscated IPv4 spellings that a lenient parser would treat as loopback
                    hostile("https://127.1/", Reason.INVALID_HOST, Reason.NON_CANONICAL_IP_LITERAL),
                    hostile("https://2130706433/", Reason.INVALID_HOST, Reason.NON_CANONICAL_IP_LITERAL),
                    hostile("https://0x7f000001/", Reason.INVALID_HOST, Reason.NON_CANONICAL_IP_LITERAL),
                    hostile("https://0x7f.0.0.1/", Reason.INVALID_HOST, Reason.NON_CANONICAL_IP_LITERAL),
                    hostile("https://0177.0.0.1/", Reason.INVALID_HOST, Reason.NON_CANONICAL_IP_LITERAL),
                    hostile("https://0/", Reason.INVALID_HOST, Reason.NON_CANONICAL_IP_LITERAL),
                    hostile("https://1.2.3.4.5/", Reason.INVALID_HOST, Reason.NON_CANONICAL_IP_LITERAL),
                    // DNS answers that point inward (rebinding and friends)
                    hostile("https://rebind.attacker.example/", Reason.BLOCKED_ADDRESS),
                    hostile("https://metadata.attacker.example/", Reason.BLOCKED_ADDRESS),
                    hostile("https://private.attacker.example/", Reason.BLOCKED_ADDRESS),
                    hostile("https://mixed.attacker.example/", Reason.BLOCKED_ADDRESS),
                    hostile("https://mixed-last.attacker.example/", Reason.BLOCKED_ADDRESS),
                    hostile("https://v6rebind.attacker.example/", Reason.BLOCKED_ADDRESS),
                    hostile("https://v6mapped.attacker.example/", Reason.BLOCKED_ADDRESS),
                    hostile("https://ula.attacker.example/", Reason.BLOCKED_ADDRESS),
                    hostile("https://127.0.0.1.nip.io/", Reason.BLOCKED_ADDRESS),
                    hostile("https://localhost.attacker.example/", Reason.BLOCKED_ADDRESS),
                    hostile("https://localhost/", Reason.INVALID_HOST),
                    // DNS failure fails closed
                    hostile("https://nxdomain.attacker.example/", Reason.DNS_FAILURE),
                    hostile("https://empty.attacker.example/", Reason.DNS_FAILURE),
                    hostile("https://throws.attacker.example/", Reason.DNS_FAILURE),
                    // Scheme
                    hostile("http://hooks.example.com/", Reason.SCHEME_NOT_HTTPS),
                    hostile("file:///etc/passwd", Reason.SCHEME_NOT_HTTPS),
                    hostile("ftp://hooks.example.com/", Reason.SCHEME_NOT_HTTPS),
                    hostile("gopher://hooks.example.com:443/_x", Reason.SCHEME_NOT_HTTPS),
                    hostile("javascript:alert(1)", Reason.SCHEME_NOT_HTTPS),
                    hostile("//hooks.example.com/hook", Reason.SCHEME_NOT_HTTPS),
                    hostile("hooks.example.com/hook", Reason.SCHEME_NOT_HTTPS),
                    // Credentials, fragments, ports
                    hostile("https://user:pass@hooks.example.com/", Reason.USERINFO_PRESENT),
                    hostile("https://hooks.example.com@127.0.0.1/", Reason.USERINFO_PRESENT),
                    hostile("https://hooks.example.com:443@127.0.0.1/", Reason.USERINFO_PRESENT),
                    hostile("https://hooks.example.com/#frag", Reason.FRAGMENT_PRESENT),
                    hostile("https://hooks.example.com/hook#", Reason.FRAGMENT_PRESENT),
                    hostile("https://hooks.example.com:8443/", Reason.PORT_NOT_ALLOWED),
                    hostile("https://hooks.example.com:22/", Reason.PORT_NOT_ALLOWED),
                    hostile("https://hooks.example.com:80/", Reason.PORT_NOT_ALLOWED),
                    hostile("https://hooks.example.com:0/", Reason.PORT_NOT_ALLOWED),
                    // Hostnames and shape
                    hostile("https:///hook", Reason.INVALID_HOST),
                    hostile("https://hooks.example.com./", Reason.INVALID_HOST),
                    hostile("https://-bad.example.com/", Reason.INVALID_HOST),
                    hostile("https://[fe80::1%25eth0]/", Reason.MALFORMED_URL, Reason.INVALID_HOST),
                    hostile("https://hooks.example.com/ x", Reason.MALFORMED_URL),
                    hostile("https://hooks.example.com\\@127.0.0.1/", Reason.MALFORMED_URL),
                    hostile("https://hooks.example.com/\r\nHost: evil", Reason.MALFORMED_URL),
                    hostile("https://höoks.example.com/", Reason.MALFORMED_URL),
                    hostile("https://hooks.example.com/" + "a".repeat(2100), Reason.MALFORMED_URL),
                    hostile("", Reason.MALFORMED_URL));
        }

        private static Arguments hostile(String url, Reason... acceptable) {
            return Arguments.of(url, java.util.List.of(acceptable));
        }

        @ParameterizedTest(name = "[{index}] rejects {0}")
        @MethodSource("hostileUrls")
        void rejectsHostileUrlWithTheExpectedReason(String url, java.util.List<Reason> acceptable) {
            WebhookUrlGuard guard = productionGuard();
            assertThatThrownBy(() -> guard.validate(url))
                    .isInstanceOfSatisfying(WebhookUrlRejectedException.class, e -> {
                        assertThat(acceptable).contains(e.reason());
                        // The message is the reason code only: no URL, credentials or host.
                        assertThat(e.getMessage()).isEqualTo(e.reason().name());
                    });
            assertThat(guard.isAllowed(url)).isFalse();
        }

        @Test
        void nullUrlIsRejected() {
            assertThatThrownBy(() -> productionGuard().validate(null))
                    .isInstanceOfSatisfying(WebhookUrlRejectedException.class,
                            e -> assertThat(e.reason()).isEqualTo(Reason.MALFORMED_URL));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "https://hooks.example.com/path?x=1&y=2",
                "https://hooks.example.com:443/path",
                "https://HOOKS.example.com/",
                "https://dual.example.com/",
                "https://8.8.8.8/",
                "https://[2606:4700:4700::1111]/",
                "https://[64:ff9b::808:808]/"})
        void allowsPublicHttpsTargets(String url) throws WebhookUrlRejectedException {
            ValidatedTarget target = productionGuard().validate(url);
            assertThat(target.addresses()).isNotEmpty();
            assertThat(target.port()).isEqualTo(443);
        }

        @Test
        void ipLiteralsAreNeverSentToTheResolver() throws WebhookUrlRejectedException {
            DnsResolver mustNotBeCalled = host -> {
                throw new AssertionError("resolver consulted for " + host);
            };
            WebhookUrlGuard guard = new WebhookUrlGuard(WebhookEgressPolicy.production(), mustNotBeCalled);
            assertThat(guard.isAllowed("https://8.8.8.8/")).isTrue();
            assertThat(guard.isAllowed("https://[::1]/")).isFalse();
            assertThat(guard.isAllowed("https://127.1/")).isFalse();
        }

        @Test
        void explicitPortAllowlistIsHonouredAndOnlyThen() throws WebhookUrlRejectedException {
            WebhookUrlGuard guard = new WebhookUrlGuard(WebhookEgressPolicy.production().withAllowedPort(8443), FAKE_DNS);
            assertThat(guard.validate("https://hooks.example.com:8443/").port()).isEqualTo(8443);
            assertThat(guard.isAllowed("https://hooks.example.com:8444/")).isFalse();
            assertThat(guard.isAllowed("https://127.0.0.1:8443/")).isFalse();
        }

        @Test
        void loopbackOptInIsOffByDefaultAndNarrowWhenOn() throws WebhookUrlRejectedException {
            int port = 18080;
            assertThat(WebhookEgressPolicy.production().toString()).contains("loopbackHttpTestPort=off");
            WebhookUrlGuard production = productionGuard();
            assertThat(production.isAllowed("http://127.0.0.1:" + port + "/")).isFalse();
            assertThat(production.isAllowed("https://127.0.0.1:" + port + "/")).isFalse();

            WebhookUrlGuard test = new WebhookUrlGuard(TestEgressPolicies.loopbackHttpForTests(port), FAKE_DNS);
            assertThat(test.validate("http://127.0.0.1:" + port + "/hook").port()).isEqualTo(port);
            assertThat(test.isAllowed("http://[::1]:" + port + "/hook")).isTrue();
            // Only that one port, only loopback, and only loopback: nothing else is relaxed.
            assertThat(test.isAllowed("http://127.0.0.1:" + (port + 1) + "/")).isFalse();
            assertThat(test.isAllowed("http://127.0.0.1/")).isFalse();
            assertThat(test.isAllowed("http://10.0.0.1:" + port + "/")).isFalse();
            assertThat(test.isAllowed("http://169.254.169.254:" + port + "/")).isFalse();
            assertThat(test.isAllowed("http://192.168.1.1:" + port + "/")).isFalse();
            assertThat(test.isAllowed("http://hooks.example.com:" + port + "/")).isFalse();
            assertThat(test.isAllowed("http://mixed.attacker.example:" + port + "/")).isFalse();
            assertThat(test.isAllowed("https://10.0.0.1:" + port + "/")).isFalse();
            assertThat(test.isAllowed("https://hooks.example.com/")).isTrue();
            // The port waiver never admits a public target: https://public:PORT must fail like any other off-list port.
            assertThat(test.isAllowed("https://hooks.example.com:" + port + "/")).isFalse();
            assertThat(test.isAllowed("https://8.8.8.8:" + port + "/")).isFalse();
            assertThat(test.isAllowed("https://mixed.attacker.example:" + port + "/")).isFalse();
            // The opt-in is http-only: https to loopback stays blocked on every port.
            assertThat(test.isAllowed("https://127.0.0.1:" + port + "/")).isFalse();
            assertThat(test.isAllowed("https://[::1]:" + port + "/")).isFalse();
            assertThatThrownBy(() -> TestEgressPolicies.loopbackHttpForTests(0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    class Signing {
        private static final String BODY = "{\"event\":\"student.updated\",\"name\":\"Zoë\"}";

        private String independentMac(String secret, String timestamp, String body) throws Exception {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "sha256=" + HexFormat.of().formatHex(
                    mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        }

        @Test
        void signatureMatchesAnIndependentHmacSha256OverTimestampDotRawBody() throws Exception {
            var signed = WebhookSigner.sign(SECRET, NOW.getEpochSecond(), BODY);
            assertThat(signed.timestamp()).isEqualTo(Long.toString(NOW.getEpochSecond()));
            assertThat(signed.signature()).matches("sha256=[0-9a-f]{64}")
                    .isEqualTo(independentMac("whsec_unit-test-secret-0123456789abcdef", signed.timestamp(), BODY));
            assertThat(WebhookSigner.HEADER_TIMESTAMP).isEqualTo("X-Hydrogen-Timestamp");
            assertThat(WebhookSigner.HEADER_SIGNATURE).isEqualTo("X-Hydrogen-Signature-256");
            // The deployed Rails/5b contract name, sent alongside with the identical value.
            assertThat(WebhookSigner.HEADER_SIGNATURE_5B).isEqualTo("X-Hydrogen-Signature");
        }

        @Test
        void theKeyIsTheFullWhsecStringsUtf8BytesNotABase64DecodedValue() throws Exception {
            // A Rails-generated secret: "whsec_" + SecureRandom.hex(24). Rails signs with the whole string as the key.
            String railsSecret = "whsec_" + "0123456789abcdef".repeat(3);
            var signed = WebhookSigner.sign(SigningSecret.of(railsSecret), NOW.getEpochSecond(), BODY);
            assertThat(signed.signature()).isEqualTo(independentMac(railsSecret, signed.timestamp(), BODY));
        }

        @Test
        void verifiesGoodSignatureAndRejectsTamperedBodySecretAndTimestamp() {
            var signed = WebhookSigner.sign(SECRET, NOW.getEpochSecond(), BODY);
            Duration tol = WebhookSigner.DEFAULT_TOLERANCE;
            assertThat(WebhookSigner.verify(SECRET, signed.timestamp(), signed.signature(), BODY, NOW, tol))
                    .isEqualTo(Verification.VALID);
            assertThat(WebhookSigner.isValid(SECRET, signed.timestamp(), signed.signature(), BODY, NOW)).isTrue();
            assertThat(WebhookSigner.verify(SECRET, signed.timestamp(), signed.signature(), BODY + " ", NOW, tol))
                    .isEqualTo(Verification.SIGNATURE_MISMATCH);
            assertThat(WebhookSigner.verify(SigningSecret.of("whsec_a-different-secret-0123456789"), signed.timestamp(),
                    signed.signature(), BODY, NOW, tol)).isEqualTo(Verification.SIGNATURE_MISMATCH);
            // Re-stamping an old signature with a fresh timestamp must fail: the timestamp is covered by the MAC.
            assertThat(WebhookSigner.verify(SECRET, Long.toString(NOW.getEpochSecond() + 1), signed.signature(), BODY,
                    NOW, tol)).isEqualTo(Verification.SIGNATURE_MISMATCH);
        }

        @Test
        void replayWindowIsSymmetricAndInclusiveAtTheTolerance() {
            Duration tol = Duration.ofSeconds(300);
            var signed = WebhookSigner.sign(SECRET, NOW.getEpochSecond(), BODY);
            assertThat(WebhookSigner.verify(SECRET, signed.timestamp(), signed.signature(), BODY, NOW.plusSeconds(300), tol))
                    .isEqualTo(Verification.VALID);
            assertThat(WebhookSigner.verify(SECRET, signed.timestamp(), signed.signature(), BODY, NOW.plusSeconds(301), tol))
                    .isEqualTo(Verification.TIMESTAMP_OUTSIDE_WINDOW);
            assertThat(WebhookSigner.verify(SECRET, signed.timestamp(), signed.signature(), BODY, NOW.minusSeconds(300), tol))
                    .isEqualTo(Verification.VALID);
            assertThat(WebhookSigner.verify(SECRET, signed.timestamp(), signed.signature(), BODY, NOW.minusSeconds(301), tol))
                    .isEqualTo(Verification.TIMESTAMP_OUTSIDE_WINDOW);
            assertThat(WebhookSigner.isValid(SECRET, signed.timestamp(), signed.signature(), BODY, NOW.plus(Duration.ofDays(1))))
                    .isFalse();
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"", "abc", "-1", "+5", "1e3", " 123", "123 ", "1234567890123", "12.5", "٣٣"})
        void verifyIsTotalOnMalformedTimestamps(String timestamp) {
            var signed = WebhookSigner.sign(SECRET, NOW.getEpochSecond(), BODY);
            assertThat(WebhookSigner.verify(SECRET, timestamp, signed.signature(), BODY, NOW, WebhookSigner.DEFAULT_TOLERANCE))
                    .isEqualTo(Verification.MALFORMED_TIMESTAMP);
        }

        @ParameterizedTest
        @MethodSource("malformedSignatures")
        void verifyIsTotalOnMalformedSignatures(String signature) {
            assertThat(WebhookSigner.verify(SECRET, Long.toString(NOW.getEpochSecond()), signature, BODY, NOW,
                    WebhookSigner.DEFAULT_TOLERANCE)).isEqualTo(Verification.MALFORMED_SIGNATURE);
        }

        static Stream<String> malformedSignatures() {
            return Stream.of("", "sha256=", "sha256=zz", "md5=00000000000000000000000000000000",
                    "sha256=" + "g".repeat(64), "sha256=" + "a".repeat(63), "sha256=" + "a".repeat(65),
                    "SHA256=" + "a".repeat(64), "sha256 =" + "a".repeat(64), null);
        }

        @Test
        void uppercaseHexOfTheCorrectMacStillVerifies() {
            var signed = WebhookSigner.sign(SECRET, NOW.getEpochSecond(), BODY);
            String upper = "sha256=" + signed.signature().substring(7).toUpperCase();
            assertThat(WebhookSigner.verify(SECRET, signed.timestamp(), upper, BODY, NOW, WebhookSigner.DEFAULT_TOLERANCE))
                    .isEqualTo(Verification.VALID);
        }

        @Test
        void secretsAreRedactedAndValidated() {
            assertThat(SECRET.toString()).doesNotContain("unit-test-secret").contains("redacted");
            assertThatThrownBy(() -> SigningSecret.of("short")).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("short");
            String generated = SigningSecret.generate(new SecureRandom());
            assertThat(generated).matches("whsec_[A-Za-z0-9_-]{43}");
            assertThat(SigningSecret.of(generated)).isNotNull();
            assertThat(SigningSecret.generate(new SecureRandom())).isNotEqualTo(generated);
        }
    }

    @Nested
    class SecretStrength {
        @Test
        void requiresAtLeast32Bytes() {
            assertThatThrownBy(() -> SigningSecret.of("0123456789abcdef0123456789abcde"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(SigningSecret.of("0123456789abcdef0123456789abcdef")).isNotNull();
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "whsec_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "00000000000000000000000000000000",
                "whsec_                                        "})
        void refusesASingleRepeatedCharacterWithOrWithoutThePrefix(String weak) {
            assertThatThrownBy(() -> SigningSecret.of(weak)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(weak);
        }

        @Test
        void acceptsRailsAndGeneratedSecrets() {
            // Rails: "whsec_" + SecureRandom.hex(24), 54 bytes.
            assertThat(SigningSecret.of("whsec_" + "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822c")).isNotNull();
            assertThat(SigningSecret.of(SigningSecret.generate(new SecureRandom()))).isNotNull();
        }
    }

    @Nested
    class Backoff {
        private final RetryBackoffPolicy policy = RetryBackoffPolicy.deterministic();

        private DeliveryAttemptResult result(ErrorCode code, int status, Duration retryAfter) {
            return new DeliveryAttemptResult(code == ErrorCode.NONE, code, status, retryAfter, "", false, null, 1);
        }

        @Test
        void exponentialDelaysAreCappedAndDeadLetterAtTheSixthAttempt() {
            DeliveryAttemptResult fail = result(ErrorCode.HTTP_SERVER_ERROR, 503, Duration.ZERO);
            assertThat(policy.decide(1, fail).delay()).isEqualTo(Duration.ofSeconds(30));
            assertThat(policy.decide(2, fail).delay()).isEqualTo(Duration.ofMinutes(2));
            assertThat(policy.decide(3, fail).delay()).isEqualTo(Duration.ofMinutes(8));
            assertThat(policy.decide(4, fail).delay()).isEqualTo(Duration.ofMinutes(32));
            assertThat(policy.decide(5, fail).delay()).isEqualTo(Duration.ofHours(1));
            for (int attempt = 1; attempt <= 5; attempt++) {
                assertThat(policy.decide(attempt, fail).action()).isEqualTo(Action.RETRY);
            }
            var last = policy.decide(6, fail);
            assertThat(last.action()).isEqualTo(Action.DEAD_LETTER);
            assertThat(last.reason()).startsWith("attempts_exhausted");
            assertThat(policy.maxAttempts()).isEqualTo(6);
        }

        @Test
        void successIsDone() {
            assertThat(policy.decide(1, result(ErrorCode.NONE, 204, Duration.ZERO)).action()).isEqualTo(Action.DONE);
        }

        @ParameterizedTest
        @ValueSource(ints = {400, 401, 403, 404, 405, 410, 413, 418, 422})
        void clientErrorsOtherThan408And429AreDeadLettered(int status) {
            assertThat(policy.decide(1, result(ErrorCode.HTTP_CLIENT_ERROR, status, Duration.ZERO)).action())
                    .isEqualTo(Action.DEAD_LETTER);
        }

        @Test
        void requestTimeoutRateLimitServerErrorAndNetworkFailuresRetry() {
            assertThat(policy.decide(1, result(ErrorCode.HTTP_REQUEST_TIMEOUT, 408, Duration.ZERO)).action()).isEqualTo(Action.RETRY);
            assertThat(policy.decide(1, result(ErrorCode.HTTP_RATE_LIMITED, 429, Duration.ZERO)).action()).isEqualTo(Action.RETRY);
            assertThat(policy.decide(1, result(ErrorCode.HTTP_SERVER_ERROR, 500, Duration.ZERO)).action()).isEqualTo(Action.RETRY);
            for (ErrorCode code : new ErrorCode[] {ErrorCode.CONNECT_FAILED, ErrorCode.TIMEOUT, ErrorCode.NETWORK_ERROR,
                    ErrorCode.TLS_FAILURE, ErrorCode.DNS_FAILURE, ErrorCode.INTERRUPTED}) {
                assertThat(policy.decide(1, result(code, 0, Duration.ZERO)).action()).as(code.name()).isEqualTo(Action.RETRY);
            }
        }

        @Test
        void redirectsAndGuardRejectionsAreNotRetried() {
            assertThat(policy.decide(1, result(ErrorCode.HTTP_REDIRECT_NOT_FOLLOWED, 302, Duration.ZERO)).action())
                    .isEqualTo(Action.DEAD_LETTER);
            assertThat(policy.decide(1, result(ErrorCode.URL_REJECTED, 0, Duration.ZERO)).action()).isEqualTo(Action.DEAD_LETTER);
            assertThat(policy.decide(1, result(ErrorCode.INVALID_REQUEST, 0, Duration.ZERO)).action()).isEqualTo(Action.DEAD_LETTER);
        }

        @Test
        void retryAfterOnlyLengthensAndIsClamped() {
            var rl = (java.util.function.Function<Duration, DeliveryAttemptResult>)
                    d -> result(ErrorCode.HTTP_RATE_LIMITED, 429, d);
            assertThat(policy.decide(1, rl.apply(Duration.ofSeconds(120))).delay()).isEqualTo(Duration.ofSeconds(120));
            assertThat(policy.decide(1, rl.apply(Duration.ofSeconds(5))).delay()).isEqualTo(Duration.ofSeconds(30));
            assertThat(policy.decide(1, rl.apply(Duration.ofDays(30))).delay()).isEqualTo(Duration.ofHours(1));
            assertThat(policy.decide(1, rl.apply(Duration.ofSeconds(-9))).delay()).isEqualTo(Duration.ofSeconds(30));
        }

        @Test
        void jitterStaysWithinPlusMinusTwentyPercent() {
            var low = new RetryBackoffPolicy(6, Duration.ofSeconds(30), 4.0, Duration.ofHours(1), 0.2, Duration.ofHours(1), () -> 0.0);
            var high = new RetryBackoffPolicy(6, Duration.ofSeconds(30), 4.0, Duration.ofHours(1), 0.2, Duration.ofHours(1), () -> 1.0);
            assertThat(low.backoffAfter(1)).isEqualTo(Duration.ofSeconds(24));
            assertThat(high.backoffAfter(1)).isEqualTo(Duration.ofSeconds(36));
            assertThat(high.backoffAfter(5)).isEqualTo(Duration.ofHours(1)); // jitter never exceeds the cap
            var wild = new RetryBackoffPolicy(6, Duration.ofSeconds(30), 4.0, Duration.ofHours(1), 0.2, Duration.ofHours(1), () -> 9.7);
            assertThat(wild.backoffAfter(1)).isEqualTo(Duration.ofSeconds(36)); // out-of-range source is clamped
            assertThat(RetryBackoffPolicy.defaults().backoffAfter(3)).isBetween(Duration.ofSeconds(384), Duration.ofSeconds(576));
        }

        @Test
        void constructorRejectsNonsense() {
            assertThatThrownBy(() -> new RetryBackoffPolicy(0, Duration.ofSeconds(1), 2, Duration.ofSeconds(2), 0, Duration.ZERO, () -> 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new RetryBackoffPolicy(3, Duration.ofSeconds(1), 0.5, Duration.ofSeconds(2), 0, Duration.ZERO, () -> 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new RetryBackoffPolicy(3, Duration.ofSeconds(1), 2, Duration.ofSeconds(2), 1.5, Duration.ZERO, () -> 0))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    class LiveDelivery {
        private HttpServer server;
        private HttpServer targetServer;
        private ExecutorService executor;
        private HttpWebhookDispatcher dispatcher;
        private final AtomicReference<Captured> captured = new AtomicReference<>();
        private final AtomicInteger redirectTargetHits = new AtomicInteger();
        private int port;

        record Captured(String method, Map<String, String> headers, byte[] body) {}

        @BeforeEach
        void start() throws IOException {
            executor = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "live-test-server");
                t.setDaemon(true);
                return t;
            });
            targetServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            targetServer.setExecutor(executor);
            targetServer.createContext("/secret", exchange -> {
                redirectTargetHits.incrementAndGet();
                reply(exchange, 200, "secret");
            });
            targetServer.start();

            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(executor);
            port = server.getAddress().getPort();
            server.createContext("/ok", exchange -> {
                capture(exchange);
                reply(exchange, 200, "{\"received\":true}");
            });
            server.createContext("/rate", exchange -> {
                exchange.getResponseHeaders().add("Retry-After", "120");
                reply(exchange, 429, "slow down");
            });
            server.createContext("/bad", exchange -> reply(exchange, 400, "bad request"));
            server.createContext("/unavailable", exchange -> reply(exchange, 503, "try later"));
            server.createContext("/redirect", exchange -> {
                exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + targetServer.getAddress().getPort() + "/secret");
                reply(exchange, 302, "");
            });
            server.createContext("/big", exchange -> stream(exchange, 32 * 1024 * 1024));
            server.createContext("/exact", exchange -> reply(exchange, 200, "x".repeat(16 * 1024)));
            server.createContext("/over", exchange -> reply(exchange, 200, "x".repeat(16 * 1024 + 1)));
            server.createContext("/hang", exchange -> sleepQuietly(30_000));
            server.createContext("/trickle", exchange -> {
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    for (int i = 0; i < 100; i++) {
                        out.write('.');
                        out.flush();
                        sleepQuietly(200);
                    }
                } catch (IOException ignored) {
                    // the client gave up, as it should
                }
            });
            server.start();

            dispatcher = dispatcherFor(port);
        }

        @AfterEach
        void stop() {
            dispatcher.close();
            server.stop(0);
            targetServer.stop(0);
            executor.shutdownNow();
        }

        private HttpWebhookDispatcher dispatcherFor(int allowedLoopbackPort) {
            var guard = new WebhookUrlGuard(TestEgressPolicies.loopbackHttpForTests(allowedLoopbackPort), FAKE_DNS);
            return new HttpWebhookDispatcher(guard, CLOCK,
                    new HttpWebhookDispatcher.Config(Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(3)));
        }

        private OutboundWebhook hook(String path, String body) {
            return new OutboundWebhook("http://127.0.0.1:" + port + path, SECRET, "student.updated", "dlv_0001", body);
        }

        private void capture(HttpExchange exchange) throws IOException {
            Map<String, String> headers = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            exchange.getRequestHeaders().forEach((k, v) -> headers.put(k, String.join(",", v)));
            captured.set(new Captured(exchange.getRequestMethod(), headers, exchange.getRequestBody().readAllBytes()));
        }

        private void reply(HttpExchange exchange, int status, String body) throws IOException {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
            exchange.close();
        }

        private void stream(HttpExchange exchange, int totalBytes) throws IOException {
            exchange.sendResponseHeaders(200, 0);
            byte[] chunk = new byte[64 * 1024];
            java.util.Arrays.fill(chunk, (byte) 'x');
            try (OutputStream out = exchange.getResponseBody()) {
                for (int sent = 0; sent < totalBytes; sent += chunk.length) {
                    out.write(chunk);
                }
            } catch (IOException ignored) {
                // the client stopped reading: that is the behaviour under test
            }
        }

        private void sleepQuietly(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Test
        void sendsExactlyTheSignedBytesWithTheDocumentedHeaders() throws Exception {
            String body = "{\"id\":\"evt_1\",\"name\":\"Zoë\",\"n\":1.50}";
            DeliveryAttemptResult result = dispatcher.deliver(hook("/ok", body));

            assertThat(result.delivered()).isTrue();
            assertThat(result.errorCode()).isEqualTo(ErrorCode.NONE);
            assertThat(result.httpStatus()).isEqualTo(200);
            assertThat(result.responseBody()).isEqualTo("{\"received\":true}");
            assertThat(result.responseTruncated()).isFalse();

            Captured request = captured.get();
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.body()).isEqualTo(body.getBytes(StandardCharsets.UTF_8));
            String timestamp = Long.toString(NOW.getEpochSecond());
            assertThat(request.headers().get("X-Hydrogen-Timestamp")).isEqualTo(timestamp);
            String expected = expectedSignature("whsec_unit-test-secret-0123456789abcdef", timestamp, body);
            assertThat(request.headers().get("X-Hydrogen-Signature-256")).matches("sha256=[0-9a-f]{64}")
                    .isEqualTo(expected);
            // The Rails/5b header name that deployed receivers already verify, with the identical value.
            assertThat(request.headers().get("X-Hydrogen-Signature")).isEqualTo(expected);
            assertThat(request.headers().get("X-Hydrogen-Event")).isEqualTo("student.updated");
            assertThat(request.headers().get("X-Hydrogen-Delivery")).isEqualTo("dlv_0001");
            assertThat(request.headers().get("Content-Type")).isEqualTo("application/json");
            assertThat(request.headers().get("User-Agent")).isEqualTo("Hydrogen-Webhooks/1");
            assertThat(request.headers()).doesNotContainKeys("Authorization", "Cookie", "Proxy-Authorization");
            // A receiver following the docs accepts it.
            for (String header : new String[] {"X-Hydrogen-Signature-256", "X-Hydrogen-Signature"}) {
                assertThat(WebhookSigner.verify(SECRET, request.headers().get("X-Hydrogen-Timestamp"),
                        request.headers().get(header), request.body(), NOW, WebhookSigner.DEFAULT_TOLERANCE))
                        .as(header).isEqualTo(Verification.VALID);
            }
        }

        private String expectedSignature(String secret, String timestamp, String body) throws Exception {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "sha256=" + HexFormat.of().formatHex(mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        }

        @Test
        void tooManyRequestsCarriesRetryAfterAndIsRetriedNoSoonerThanAsked() {
            DeliveryAttemptResult result = dispatcher.deliver(hook("/rate", "{}"));
            assertThat(result.delivered()).isFalse();
            assertThat(result.errorCode()).isEqualTo(ErrorCode.HTTP_RATE_LIMITED);
            assertThat(result.httpStatus()).isEqualTo(429);
            assertThat(result.retryAfter()).isEqualTo(Duration.ofSeconds(120));
            var decision = RetryBackoffPolicy.deterministic().decide(1, result);
            assertThat(decision.action()).isEqualTo(Action.RETRY);
            assertThat(decision.delay()).isEqualTo(Duration.ofSeconds(120));
        }

        @Test
        void badRequestIsDeadLettered() {
            DeliveryAttemptResult result = dispatcher.deliver(hook("/bad", "{}"));
            assertThat(result.errorCode()).isEqualTo(ErrorCode.HTTP_CLIENT_ERROR);
            assertThat(result.httpStatus()).isEqualTo(400);
            assertThat(RetryBackoffPolicy.deterministic().decide(1, result).action()).isEqualTo(Action.DEAD_LETTER);
        }

        @Test
        void serviceUnavailableIsRetried() {
            DeliveryAttemptResult result = dispatcher.deliver(hook("/unavailable", "{}"));
            assertThat(result.errorCode()).isEqualTo(ErrorCode.HTTP_SERVER_ERROR);
            assertThat(RetryBackoffPolicy.deterministic().decide(1, result).action()).isEqualTo(Action.RETRY);
        }

        @Test
        void redirectIsNeverFollowedSoAPublicEndpointCannotBounceUsInward() {
            DeliveryAttemptResult result = dispatcher.deliver(hook("/redirect", "{}"));
            assertThat(result.httpStatus()).isEqualTo(302);
            assertThat(result.errorCode()).isEqualTo(ErrorCode.HTTP_REDIRECT_NOT_FOLLOWED);
            assertThat(result.delivered()).isFalse();
            assertThat(redirectTargetHits).hasValue(0);
            assertThat(RetryBackoffPolicy.deterministic().decide(1, result).action()).isEqualTo(Action.DEAD_LETTER);
        }

        @Test
        void hugeResponseBodyIsTruncatedAtSixteenKilobytesWithoutBufferingIt() {
            long started = System.nanoTime();
            DeliveryAttemptResult result = dispatcher.deliver(hook("/big", "{}"));
            long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();

            assertThat(result.delivered()).isTrue();
            assertThat(result.responseTruncated()).isTrue();
            assertThat(result.responseBody()).hasSize(HttpWebhookDispatcher.MAX_RESPONSE_BYTES);
            assertThat(HttpWebhookDispatcher.MAX_RESPONSE_BYTES).isEqualTo(16 * 1024);
            assertThat(millis).as("did not wait for 32 MB").isLessThan(10_000);
        }

        @Test
        void bodyExactlyAtTheLimitIsNotMarkedTruncatedButOneByteMoreIs() {
            DeliveryAttemptResult exact = dispatcher.deliver(hook("/exact", "{}"));
            assertThat(exact.responseBody()).hasSize(16 * 1024);
            assertThat(exact.responseTruncated()).isFalse();
            DeliveryAttemptResult over = dispatcher.deliver(hook("/over", "{}"));
            assertThat(over.responseBody()).hasSize(16 * 1024);
            assertThat(over.responseTruncated()).isTrue();
        }

        @Test
        void serverThatNeverRespondsTimesOut() {
            DeliveryAttemptResult result = dispatcher.deliver(hook("/hang", "{}"));
            assertThat(result.delivered()).isFalse();
            assertThat(result.errorCode()).isEqualTo(ErrorCode.TIMEOUT);
            // requestTimeout is 1s; the server would hang for 30s. Generous for a loaded CI runner, far below "never".
            assertThat(result.durationMillis()).isLessThan(10_000);
            assertThat(RetryBackoffPolicy.deterministic().decide(1, result).action()).isEqualTo(Action.RETRY);
        }

        @Test
        void trickledBodyIsCutOffByOurOwnTotalDeadlineNotTheRequestTimeout() {
            // requestTimeout deliberately far longer than totalTimeout, so only the total deadline can end this.
            var guard = new WebhookUrlGuard(TestEgressPolicies.loopbackHttpForTests(port), FAKE_DNS);
            try (HttpWebhookDispatcher slow = new HttpWebhookDispatcher(guard, CLOCK,
                    new HttpWebhookDispatcher.Config(Duration.ofSeconds(2), Duration.ofSeconds(30), Duration.ofSeconds(2)))) {
                long started = System.nanoTime();
                DeliveryAttemptResult result = slow.deliver(hook("/trickle", "{}"));
                long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
                assertThat(result.errorCode()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(millis).as("stopped by the 2s total deadline, long before the 20s body or the 30s request timeout")
                        .isBetween(1_800L, 12_000L);
            }
        }

        @Test
        void connectionRefusedIsAConnectFailureAndIsRetried() throws IOException {
            int closedPort;
            try (var socket = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                closedPort = socket.getLocalPort();
            }
            try (HttpWebhookDispatcher other = dispatcherFor(closedPort)) {
                DeliveryAttemptResult result = other.deliver(
                        new OutboundWebhook("http://127.0.0.1:" + closedPort + "/", SECRET, "x.y", "d1", "{}"));
                assertThat(result.errorCode()).isIn(ErrorCode.CONNECT_FAILED, ErrorCode.NETWORK_ERROR, ErrorCode.TIMEOUT);
                assertThat(RetryBackoffPolicy.deterministic().decide(1, result).action()).isEqualTo(Action.RETRY);
            }
        }

        @Test
        void urlIsRevalidatedImmediatelyBeforeSendSoARebindBetweenSaveAndSendIsCaught() throws Exception {
            AtomicInteger lookups = new AtomicInteger();
            DnsResolver flipping = host -> lookups.incrementAndGet() == 1
                    ? new InetAddress[] {ip("93.184.216.34")}
                    : new InetAddress[] {ip("127.0.0.1")};
            WebhookUrlGuard guard = new WebhookUrlGuard(WebhookEgressPolicy.production(), flipping);
            String url = "https://flip.attacker.example/hook";

            guard.validate(url); // "on save": looks public
            try (HttpWebhookDispatcher flipDispatcher = new HttpWebhookDispatcher(guard, CLOCK,
                    new HttpWebhookDispatcher.Config(Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(3)))) {
                DeliveryAttemptResult result = flipDispatcher.deliver(new OutboundWebhook(url, SECRET, "x.y", "d1", "{}"));
                assertThat(result.delivered()).isFalse();
                assertThat(result.errorCode()).isEqualTo(ErrorCode.URL_REJECTED);
                assertThat(result.urlRejection()).isEqualTo(Reason.BLOCKED_ADDRESS);
                assertThat(result.httpStatus()).isZero();
            }
            assertThat(lookups).hasValue(2);
        }

        @Test
        void dnsFailureIsRetryableButAHostileUrlIsNot() {
            DeliveryAttemptResult dns = dispatcher.deliver(
                    new OutboundWebhook("https://nxdomain.attacker.example/", SECRET, "x.y", "d1", "{}"));
            assertThat(dns.errorCode()).isEqualTo(ErrorCode.DNS_FAILURE);
            assertThat(RetryBackoffPolicy.deterministic().decide(1, dns).action()).isEqualTo(Action.RETRY);

            DeliveryAttemptResult hostile = dispatcher.deliver(
                    new OutboundWebhook("https://169.254.169.254/latest/meta-data/", SECRET, "x.y", "d1", "{}"));
            assertThat(hostile.errorCode()).isEqualTo(ErrorCode.URL_REJECTED);
            assertThat(RetryBackoffPolicy.deterministic().decide(1, hostile).action()).isEqualTo(Action.DEAD_LETTER);
        }

        @Test
        void headerInjectionAndOversizedBodiesAreRefusedBeforeAnyConnection() {
            assertThat(dispatcher.deliver(new OutboundWebhook("http://127.0.0.1:" + port + "/ok", SECRET,
                    "evt\r\nX-Evil: 1", "d1", "{}")).errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
            assertThat(dispatcher.deliver(new OutboundWebhook("http://127.0.0.1:" + port + "/ok", SECRET,
                    "evt", "d 1", "{}")).errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
            assertThat(dispatcher.deliver(hook("/ok", "x".repeat(HttpWebhookDispatcher.MAX_REQUEST_BYTES + 1)))
                    .errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
            assertThat(captured.get()).isNull();
        }

        @Test
        void resultsAndRequestsNeverLeakSecretsUrlsOrBodiesIntoToString() {
            String url = "http://127.0.0.1:" + port + "/ok?token=SUPERSECRETTOKEN";
            OutboundWebhook webhook = new OutboundWebhook(url, SECRET, "student.updated", "dlv_0001", "{\"ssn\":\"123-45-6789\"}");
            DeliveryAttemptResult result = dispatcher.deliver(webhook);
            for (String text : new String[] {webhook.toString(), result.toString()}) {
                assertThat(text).doesNotContain("SUPERSECRETTOKEN", "123-45-6789", "unit-test-secret", "127.0.0.1", "received");
            }
            DeliveryAttemptResult rejected = dispatcher.deliver(
                    new OutboundWebhook("https://user:hunter2@hooks.example.com/", SECRET, "x.y", "d1", "{}"));
            assertThat(rejected.toString()).doesNotContain("hunter2", "hooks.example.com");
            assertThat(rejected.urlRejection()).isEqualTo(Reason.USERINFO_PRESENT);
        }
    }
}
