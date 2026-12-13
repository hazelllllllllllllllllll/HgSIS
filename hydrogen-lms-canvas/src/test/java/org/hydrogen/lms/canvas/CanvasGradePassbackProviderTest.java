package org.hydrogen.lms.canvas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.spi.LmsGradePassbackProvider;
import org.hydrogen.spi.LmsGradePassbackProvider.GradePassbackItem;
import org.hydrogen.spi.LmsGradePassbackProvider.PassbackReceipt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class CanvasGradePassbackProviderTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-13T12:00:00Z"), ZoneOffset.UTC);
    private static final String SECRET_TOKEN = "canvas-secret-token-9f8e7d6c5b4a";

    private HttpServer server;
    private final List<CapturedHttpCall> capturedCalls = new CopyOnWriteArrayList<>();

    record CapturedHttpCall(String method, String rawPath, String authorization, String idempotencyKey, String body) {}

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void serviceLoaderDiscoversCanvasLmsProviderAndStartsFailClosed() {
        List<LmsGradePassbackProvider> providers = ServiceLoader.load(LmsGradePassbackProvider.class)
                .stream()
                .map(ServiceLoader.Provider::get)
                .filter(p -> "canvas-lms".equals(p.providerId()))
                .toList();

        assertThat(providers).hasSize(1);
        LmsGradePassbackProvider discovered = providers.getFirst();
        assertThat(discovered).isInstanceOf(CanvasGradePassbackProvider.class);
        assertThat(((CanvasGradePassbackProvider) discovered).isConfigured()).isFalse();

        GradePassbackItem item1 = new GradePassbackItem(
                "course-101", "sensitive-student-ssn-12345", "assign-1", new BigDecimal("92.50"), new BigDecimal("100"));
        GradePassbackItem item2 = new GradePassbackItem(
                "course-101", "sensitive-student-ssn-67890", "assign-1", new BigDecimal("88.00"), new BigDecimal("100"));

        PassbackReceipt receipt = discovered.push(List.of(item1, item2));

        assertThat(receipt.accepted()).isZero();
        assertThat(receipt.rejections()).hasSize(2);
        assertThat(receipt.rejections())
                .allSatisfy(reason -> assertThat(reason)
                        .contains("not configured")
                        .doesNotContain("sensitive-student-ssn"));
    }

    @Test
    void physicalJarOmissionYieldsEmptyServiceLoaderWithoutErrors() {
        ClassLoader canvasFreeLoader = new CanvasExcludingClassLoader(LmsGradePassbackProvider.class.getClassLoader());

        Optional<LmsGradePassbackProvider> discovered = ServiceLoader.load(LmsGradePassbackProvider.class, canvasFreeLoader)
                .stream()
                .map(ServiceLoader.Provider::get)
                .filter(p -> "canvas-lms".equals(p.providerId()))
                .findFirst();

        assertThat(discovered).isEmpty();
        assertThatThrownBy(() -> canvasFreeLoader.loadClass("org.hydrogen.lms.canvas.CanvasGradePassbackProvider"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void realHttpServerBatchPassbackGroupsByCourseAndAssignmentWithBearerAuthAndDeterministicIdempotencyKey() {
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedCalls.add(new CapturedHttpCall(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                    body));
            byte[] response = "{\"id\":771,\"workflow_state\":\"queued\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        URI loopbackUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        CanvasConfig config = new CanvasConfig(loopbackUri, SECRET_TOKEN, CanvasRetryPolicy.DEFAULT, true);
        HttpCanvasTransport transport = new HttpCanvasTransport(config);
        CanvasGradePassbackProvider provider = new CanvasGradePassbackProvider(config, transport);

        List<GradePassbackItem> batch = List.of(
                new GradePassbackItem("101", "stu-200", "555", new BigDecimal("95.75"), new BigDecimal("100")),
                new GradePassbackItem("101", "stu-100", "555", new BigDecimal("84.00"), new BigDecimal("100")),
                new GradePassbackItem("101", "stu-300", "556", null, new BigDecimal("50")));

        PassbackReceipt receipt = provider.push(batch);

        assertThat(receipt.accepted()).isEqualTo(3);
        assertThat(receipt.rejections()).isEmpty();
        assertThat(capturedCalls).hasSize(2);

        CapturedHttpCall firstCall = capturedCalls.get(0);
        assertThat(firstCall.method()).isEqualTo("POST");
        assertThat(firstCall.rawPath()).isEqualTo("/api/v1/courses/101/assignments/555/submissions/update_grades");
        assertThat(firstCall.authorization()).isEqualTo("Bearer " + SECRET_TOKEN);
        assertThat(firstCall.idempotencyKey()).hasSize(64).matches("[0-9a-f]{64}");

        ObjectMapper mapper = new ObjectMapper();
        JsonNode firstJson = mapper.readTree(firstCall.body());
        assertThat(firstJson.path("grade_data").path("stu-100").path("posted_grade").asString()).isEqualTo("84.00");
        assertThat(firstJson.path("grade_data").path("stu-200").path("posted_grade").asString()).isEqualTo("95.75");

        CapturedHttpCall secondCall = capturedCalls.get(1);
        assertThat(secondCall.rawPath()).isEqualTo("/api/v1/courses/101/assignments/556/submissions/update_grades");
        assertThat(secondCall.idempotencyKey())
                .hasSize(64)
                .matches("[0-9a-f]{64}")
                .isNotEqualTo(firstCall.idempotencyKey());
        JsonNode secondJson = mapper.readTree(secondCall.body());
        assertThat(secondJson.path("grade_data").path("stu-300").path("posted_grade").asString()).isEmpty();

        // Re-pushing the same assignment items in reversed student order must yield the exact same Idempotency-Key
        List<GradePassbackItem> reordered = List.of(
                new GradePassbackItem("101", "stu-100", "555", new BigDecimal("84.00"), new BigDecimal("100")),
                new GradePassbackItem("101", "stu-200", "555", new BigDecimal("95.75"), new BigDecimal("100")));
        provider.push(reordered);

        assertThat(capturedCalls).hasSize(3);
        assertThat(capturedCalls.get(2).idempotencyKey()).isEqualTo(firstCall.idempotencyKey());
    }

    @Test
    void retriesHttp429And503RespectingRetryAfterUpToCapAndPreservesIdempotencyKey() {
        AtomicInteger attempts = new AtomicInteger(0);
        server.createContext("/", exchange -> {
            int attempt = attempts.incrementAndGet();
            capturedCalls.add(new CapturedHttpCall(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));

            if (attempt == 1) {
                // 429 with 2s Retry-After
                byte[] err = "{\"errors\":\"rate_limited\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Retry-After", "2");
                exchange.sendResponseHeaders(429, err.length);
                exchange.getResponseBody().write(err);
            } else if (attempt == 2) {
                // 503 with huge 120s Retry-After -> must be capped to maxRetryDelay (3s)
                byte[] err = "{\"errors\":\"service_unavailable\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Retry-After", "120");
                exchange.sendResponseHeaders(503, err.length);
                exchange.getResponseBody().write(err);
            } else {
                byte[] ok = "{\"id\":901,\"workflow_state\":\"queued\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, ok.length);
                exchange.getResponseBody().write(ok);
            }
            exchange.close();
        });
        server.start();

        List<Duration> recordedSleeps = new ArrayList<>();
        CanvasRetryPolicy policy = new CanvasRetryPolicy(3, Duration.ofMillis(100), Duration.ofSeconds(3), Duration.ofSeconds(10));
        URI loopbackUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        CanvasConfig config = new CanvasConfig(loopbackUri, SECRET_TOKEN, policy, true);
        HttpCanvasTransport transport = new HttpCanvasTransport(
                config, new ObjectMapper(), FIXED_CLOCK, recordedSleeps::add, InetAddress::getAllByName);
        CanvasGradePassbackProvider provider = new CanvasGradePassbackProvider(config, transport);

        PassbackReceipt receipt = provider.push(List.of(
                new GradePassbackItem("course-9", "stu-1", "assign-7", new BigDecimal("100"), new BigDecimal("100"))));

        assertThat(receipt.accepted()).isEqualTo(1);
        assertThat(receipt.rejections()).isEmpty();
        assertThat(attempts.get()).isEqualTo(3);
        assertThat(recordedSleeps).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(3));
        assertThat(capturedCalls)
                .extracting(CapturedHttpCall::idempotencyKey)
                .hasSize(3)
                .containsOnly(capturedCalls.getFirst().idempotencyKey());
    }

    @Test
    void exhaustedRetriesOrAuthErrorThrowsWithoutLeakingBearerTokenEvenIfUpstreamEchoesToken() {
        AtomicInteger attempts = new AtomicInteger(0);
        server.createContext("/", exchange -> {
            attempts.incrementAndGet();
            // Malicious/misconfigured upstream echoes back the secret bearer token in error payload
            byte[] err = ("{\"error\":\"Rejected token " + SECRET_TOKEN + " due to throttling\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Retry-After", "1");
            exchange.sendResponseHeaders(429, err.length);
            exchange.getResponseBody().write(err);
            exchange.close();
        });
        server.start();

        CanvasRetryPolicy policy = new CanvasRetryPolicy(2, Duration.ofMillis(10), Duration.ofMillis(50), Duration.ofSeconds(5));
        URI loopbackUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        CanvasConfig config = new CanvasConfig(loopbackUri, SECRET_TOKEN, policy, true);
        HttpCanvasTransport transport = new HttpCanvasTransport(
                config, new ObjectMapper(), FIXED_CLOCK, d -> {}, InetAddress::getAllByName);
        CanvasGradePassbackProvider provider = new CanvasGradePassbackProvider(config, transport);

        assertThatThrownBy(() -> provider.push(List.of(
                        new GradePassbackItem("course-1", "stu-1", "assign-1", new BigDecimal("90"), new BigDecimal("100")))))
                .isInstanceOf(CanvasTransportException.class)
                .satisfies(ex -> {
                    CanvasTransportException cte = (CanvasTransportException) ex;
                    assertThat(cte.statusCode()).isEqualTo(429);
                    assertThat(cte.getMessage()).contains("429").doesNotContain(SECRET_TOKEN);
                });
        // Initial attempt + 2 retries = 3 total attempts
        assertThat(attempts.get()).isEqualTo(3);
    }

    @Test
    void partialBatchRejectionCollectsNonPiiReasonsWhileValidSiblingItemsSucceed() {
        SimulatorCanvasTransport simulator = new SimulatorCanvasTransport();
        CanvasConfig config = new CanvasConfig("https://district.instructure.com", SECRET_TOKEN);
        CanvasGradePassbackProvider provider = new CanvasGradePassbackProvider(config, simulator);

        String piiStudentToken = "Jane-Doe-SSN-999-00-1234";
        List<GradePassbackItem> mixedBatch = List.of(
                // 0: valid
                new GradePassbackItem("sec-100", "stu-valid-1", "hw-1", new BigDecimal("98.5"), new BigDecimal("100")),
                // 1: path traversal in sectionRef
                new GradePassbackItem("../admin", piiStudentToken, "hw-1", new BigDecimal("90"), new BigDecimal("100")),
                // 2: path traversal in assignmentRef
                new GradePassbackItem("sec-100", piiStudentToken, "hw-1/../../users", new BigDecimal("90"), new BigDecimal("100")),
                // 3: unsafe studentRef containing slash/PII
                new GradePassbackItem("sec-100", "users/" + piiStudentToken, "hw-1", new BigDecimal("90"), new BigDecimal("100")),
                // 4: negative score
                new GradePassbackItem("sec-100", piiStudentToken, "hw-1", new BigDecimal("-0.01"), new BigDecimal("100")),
                // 5: zero maxScore
                new GradePassbackItem("sec-100", piiStudentToken, "hw-1", new BigDecimal("10"), BigDecimal.ZERO),
                // 6: negative maxScore
                new GradePassbackItem("sec-100", piiStudentToken, "hw-1", new BigDecimal("10"), new BigDecimal("-5")),
                // 7: valid extra credit (score > maxScore, score >= 0, maxScore > 0)
                new GradePassbackItem("sec-100", "stu-valid-2", "hw-1", new BigDecimal("105"), new BigDecimal("100")),
                // 8: duplicate student in same (sectionRef, assignmentRef)
                new GradePassbackItem("sec-100", "stu-valid-1", "hw-1", new BigDecimal("70"), new BigDecimal("100")),
                // 9: valid zero score
                new GradePassbackItem("sec-200", "stu-valid-3", "quiz-2", BigDecimal.ZERO, new BigDecimal("25")));

        PassbackReceipt receipt = provider.push(mixedBatch);

        assertThat(receipt.accepted()).isEqualTo(3);
        assertThat(receipt.rejections()).hasSize(7);
        assertThat(receipt.rejections())
                .allSatisfy(reason -> assertThat(reason)
                        .doesNotContain(piiStudentToken)
                        .doesNotContain("../admin")
                        .doesNotContain("hw-1/../../users"));

        assertThat(simulator.requests()).hasSize(2);
        assertThat(simulator.appliedGrade("sec-100", "hw-1", "stu-valid-1")).contains(new BigDecimal("98.5"));
        assertThat(simulator.appliedGrade("sec-100", "hw-1", "stu-valid-2")).contains(new BigDecimal("105"));
        assertThat(simulator.appliedGrade("sec-200", "quiz-2", "stu-valid-3")).contains(BigDecimal.ZERO);
    }

    @Test
    void canvasConfigToStringRedactsBearerTokenCompletely() {
        CanvasConfig config = new CanvasConfig("https://canvas.district.k12.mi.us/", SECRET_TOKEN);

        assertThat(config.baseUri()).isEqualTo(URI.create("https://canvas.district.k12.mi.us"));
        assertThat(config.toString())
                .contains("https://canvas.district.k12.mi.us")
                .contains("REDACTED")
                .doesNotContain(SECRET_TOKEN)
                .doesNotContain("canvas-secret");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://district.instructure.com",
            "http://127.0.0.1:8080",
            "https://127.0.0.1",
            "https://127.255.255.254",
            "https://localhost",
            "https://sub.localhost",
            "https://169.254.169.254",
            "https://169.254.169.254/latest/meta-data/",
            "https://10.0.0.1",
            "https://10.255.255.255",
            "https://172.16.0.1",
            "https://172.31.255.254",
            "https://192.168.0.1",
            "https://192.168.100.50",
            "https://100.64.0.1",
            "https://0.0.0.0",
            "https://[::1]",
            "https://[fc00::1]",
            "https://[fd00:ec2::254]",
            "https://[fe80::1]",
            "https://[::ffff:169.254.169.254]",
            "https://[::ffff:10.0.0.1]",
            "https://2852039166",
            "https://0x7f000001",
            "https://0177.0.0.1",
            "https://user:pass@district.instructure.com",
            "https://api-token@district.instructure.com",
            "https://@district.instructure.com",
            "https://district.instructure.com?redirect=http://169.254.169.254",
            "https://district.instructure.com#frag",
            "https://district.instructure.com/api/../admin",
            "ftp://district.instructure.com",
            "file:///etc/passwd"
    })
    void ssrfEndpointValidatorRefusesInsecurePrivateMetadataAndUserinfoUrls(String forbiddenUrl) {
        assertThatThrownBy(() -> CanvasEndpointValidator.validateBaseUri(forbiddenUrl))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CanvasConfig(forbiddenUrl, SECRET_TOKEN))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void loopbackTestOverrideStillRefusesMetadataAndPrivateNetworkTargets() {
        assertThatThrownBy(() -> new CanvasConfig(
                        URI.create("http://169.254.169.254"), SECRET_TOKEN, CanvasRetryPolicy.DEFAULT, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CanvasConfig(
                        URI.create("http://10.0.0.1:8080"), SECRET_TOKEN, CanvasRetryPolicy.DEFAULT, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CanvasConfig(
                        URI.create("http://user:pass@127.0.0.1:8080"), SECRET_TOKEN, CanvasRetryPolicy.DEFAULT, true))
                .isInstanceOf(IllegalArgumentException.class);

        // Public routable IPv4 (e.g., 172.15.x.x and 172.32.x.x outside 172.16.0.0/12) over HTTPS is allowed
        URI allowedBoundaryLow = CanvasEndpointValidator.validateBaseUri("https://172.15.255.254");
        URI allowedBoundaryHigh = CanvasEndpointValidator.validateBaseUri("https://172.32.0.1");
        assertThat(allowedBoundaryLow).isEqualTo(URI.create("https://172.15.255.254"));
        assertThat(allowedBoundaryHigh).isEqualTo(URI.create("https://172.32.0.1"));
    }

    @Test
    void httpTransportRefusesDnsRebindingToMetadataAddressBeforeConnecting() {
        CanvasConfig config = new CanvasConfig("https://evil-rebinding.example.edu", SECRET_TOKEN);
        HttpCanvasTransport transport = new HttpCanvasTransport(
                config,
                new ObjectMapper(),
                FIXED_CLOCK,
                d -> {},
                host -> new InetAddress[] {InetAddress.getByAddress(host, new byte[] {(byte) 169, (byte) 254, (byte) 169, (byte) 254})});
        CanvasGradePassbackProvider provider = new CanvasGradePassbackProvider(config, transport);

        assertThatThrownBy(() -> provider.push(List.of(
                        new GradePassbackItem("101", "stu-1", "202", new BigDecimal("95"), new BigDecimal("100")))))
                .isInstanceOf(CanvasTransportException.class)
                .satisfies(ex -> assertThat(ex.getMessage())
                        .containsIgnoringCase("private")
                        .doesNotContain(SECRET_TOKEN));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            ".",
            "..",
            "../101",
            "101/../202",
            "101..202",
            "101/202",
            "101\\202",
            "101%2F202",
            "%2e%2e",
            "101?override=true",
            "101# anchor",
            " 101",
            "101 "
    })
    void refusesPathTraversalAndUnsafeCharactersInSectionAssignmentAndStudentRefs(String badRef) {
        SimulatorCanvasTransport simulator = new SimulatorCanvasTransport();
        CanvasConfig config = new CanvasConfig("https://district.instructure.com", SECRET_TOKEN);
        CanvasGradePassbackProvider provider = new CanvasGradePassbackProvider(config, simulator);

        PassbackReceipt badSection = provider.push(List.of(
                new GradePassbackItem(badRef, "stu-1", "assign-1", new BigDecimal("90"), new BigDecimal("100"))));
        PassbackReceipt badAssignment = provider.push(List.of(
                new GradePassbackItem("sec-1", "stu-1", badRef, new BigDecimal("90"), new BigDecimal("100"))));
        PassbackReceipt badStudent = provider.push(List.of(
                new GradePassbackItem("sec-1", badRef, "assign-1", new BigDecimal("90"), new BigDecimal("100"))));

        assertThat(badSection.accepted()).isZero();
        assertThat(badSection.rejections()).hasSize(1);
        assertThat(badAssignment.accepted()).isZero();
        assertThat(badAssignment.rejections()).hasSize(1);
        assertThat(badStudent.accepted()).isZero();
        assertThat(badStudent.rejections()).hasSize(1);
        assertThat(simulator.requests()).isEmpty();
    }

    /** Isolated ClassLoader simulating a district deployment without {@code hydrogen-lms-canvas.jar}. */
    private static final class CanvasExcludingClassLoader extends ClassLoader {

        private static final String SERVICE_RESOURCE =
                "META-INF/services/" + LmsGradePassbackProvider.class.getName();

        private CanvasExcludingClassLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("org.hydrogen.lms.canvas.")) {
                throw new ClassNotFoundException("Physically omitted from Canvas-free install: " + name);
            }
            return super.loadClass(name, resolve);
        }

        @Override
        public URL getResource(String name) {
            if (SERVICE_RESOURCE.equals(name)) {
                return null;
            }
            return super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (SERVICE_RESOURCE.equals(name)) {
                return Collections.emptyEnumeration();
            }
            return super.getResources(name);
        }
    }
}
