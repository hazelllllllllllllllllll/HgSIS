package org.hydrogen.hub.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.ServletInputStream;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.hydrogen.hub.config.CountyHubConfiguration;
import org.hydrogen.hub.ingest.CountyIngestAuthException;
import org.hydrogen.hub.ingest.CountyIngestSignatureVerifier;
import org.hydrogen.hub.ingest.CountySnapshotIngestService;
import org.hydrogen.hub.model.CountyAlert;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.model.CountyMetricPoint;
import org.hydrogen.hub.model.CountySnapshot;
import org.hydrogen.hub.repository.CountyIngestRepository;
import org.hydrogen.hub.repository.CountyMetricsRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Pure-JVM Spring MVC tests for {@code POST /api/ingest/snapshots}, covering HMAC verification,
 * replay window, district status checks, PII rejection, small-cell rejection, idempotent replay,
 * and 256 KB body capping.
 */
@SpringBootTest(
        classes = CountySnapshotIngestControllerTest.TestApp.class,
        properties = {
            "hydrogen.roles=hub",
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.hub.ingest.secrets.plymouth-canton=" + CountySnapshotIngestControllerTest.PLYMOUTH_SECRET,
            "hydrogen.hub.ingest.secrets.inactive-district=" + CountySnapshotIngestControllerTest.INACTIVE_SECRET
        })
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class CountySnapshotIngestControllerTest {

    static final String PLYMOUTH_SECRET = "whsec_plymouth_canton_test_secret_0123456789abcdef";
    static final String INACTIVE_SECRET = "whsec_inactive_district_test_secret_fedcba9876543210";
    static final Instant FIXED_NOW = Instant.parse("2026-12-13T15:00:00Z");

    @Autowired
    MockMvc mockMvc;

    @Autowired
    StubIngestRepository repository;

    @BeforeEach
    void resetRepo() {
        repository.reset();
    }

    @Test
    void validSignedPayloadIngestsCleanlyAndSetsNoStoreHeader() throws Exception {
        String body = validPayloadJson();
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(PLYMOUTH_SECRET, ts, body.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(jsonPath("$.status").value("accepted"))
                .andExpect(jsonPath("$.districtSlug").value("plymouth-canton"))
                .andExpect(jsonPath("$.schoolYear").value("2026-27"))
                .andExpect(jsonPath("$.snapshotDate").value("2026-12-12"))
                .andExpect(jsonPath("$.subgroupMetricsUpserted").value(2))
                .andExpect(jsonPath("$.alertsUpserted").value(1));

        assertThat(repository.snapshots).hasSize(1);
        assertThat(repository.metricPoints).hasSize(2);
        assertThat(repository.alerts).hasSize(1);
    }

    @Test
    void validSignedPayloadWithoutDistrictHeaderResolvesDistrictFromBody() throws Exception {
        String body = validPayloadJson();
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(PLYMOUTH_SECRET, ts, body.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.districtSlug").value("plymouth-canton"));
    }

    @Test
    void tamperedBodyReturns401() throws Exception {
        String body = validPayloadJson();
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(PLYMOUTH_SECRET, ts, body.getBytes(StandardCharsets.UTF_8));
        String tampered = body.replace("16420", "16421");

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig)
                        .content(tampered))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.error").value("unauthorized"));

        assertThat(repository.snapshots).isEmpty();
    }

    @Test
    void staleAndFutureTimestampsReturn401() throws Exception {
        String body = validPayloadJson();
        long staleTs = FIXED_NOW.getEpochSecond() - 301;
        String staleSig =
                CountyIngestSignatureVerifier.sign(PLYMOUTH_SECRET, staleTs, body.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(staleTs))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, staleSig)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", "no-store"));

        long futureTs = FIXED_NOW.getEpochSecond() + 301;
        String futureSig =
                CountyIngestSignatureVerifier.sign(PLYMOUTH_SECRET, futureTs, body.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(futureTs))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, futureSig)
                        .content(body))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void unknownInactiveAndMissingHeaderRequestsReturn401() throws Exception {
        String unknownBody = validPayloadJson().replace("plymouth-canton", "unknown-district");
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(
                PLYMOUTH_SECRET, ts, unknownBody.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "unknown-district")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig)
                        .content(unknownBody))
                .andExpect(status().isUnauthorized());

        // Inactive district with valid configured secret still fails closed with 401!
        String inactiveBody = validPayloadJson().replace("plymouth-canton", "inactive-district");
        String inactiveSig = CountyIngestSignatureVerifier.sign(
                INACTIVE_SECRET, ts, inactiveBody.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "inactive-district")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, inactiveSig)
                        .content(inactiveBody))
                .andExpect(status().isUnauthorized());

        // Missing HMAC headers -> 401
        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayloadJson()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void piiFieldInjectionReturns400() throws Exception {
        String piiBody = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 16420,
                  "totalEnrollmentSuppressed": false,
                  "suppressionThreshold": 10,
                  "firstName": "Jane",
                  "studentId": 42,
                  "subgroupMetrics": [],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(
                PLYMOUTH_SECRET, ts, piiBody.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig)
                        .content(piiBody))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.error").value("pii_rejected"));

        assertThat(repository.snapshots).isEmpty();
    }

    @Test
    void unsuppressedSmallCellReturns400() throws Exception {
        String smallCellBody = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 5,
                  "totalEnrollmentSuppressed": false,
                  "attendanceRateBps": 9100,
                  "attendanceRateSuppressed": false,
                  "chronicAbsentCount": 5,
                  "chronicAbsentSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(
                PLYMOUTH_SECRET, ts, smallCellBody.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig)
                        .content(smallCellBody))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.error").value("small_cell_violation"));

        assertThat(repository.snapshots).isEmpty();
    }

    @Test
    void oversizedBodyReturns413() throws Exception {
        byte[] oversized = new byte[256 * 1024 + 1];
        java.util.Arrays.fill(oversized, (byte) ' ');
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(PLYMOUTH_SECRET, ts, oversized);

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig)
                        .content(oversized))
                .andExpect(status().isContentTooLarge())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.error").value("payload_too_large"));
    }

    @Test
    void chunkedStreamingOversizedBodyWithUnknownContentLengthReturns413() throws Exception {
        byte[] oversized = new byte[300 * 1024];
        java.util.Arrays.fill(oversized, (byte) ' ');
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(PLYMOUTH_SECRET, ts, oversized);
        AtomicInteger bytesRead = new AtomicInteger();

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.TRANSFER_ENCODING, "chunked")
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig)
                        .with(request -> streamingUnknownLengthRequest(request, oversized, bytesRead)))
                .andExpect(status().isContentTooLarge())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.error").value("payload_too_large"));

        // Proves Content-Length was -1 and readBoundedBody streamed past 256 KB then halted early with null
        assertThat(bytesRead.get()).isGreaterThan(256 * 1024).isLessThan(oversized.length);
        assertThat(repository.snapshots).isEmpty();
    }

    @Test
    void mismatchedDistrictHeaderAndBodySlugReturns401() throws Exception {
        String bodyForOtherDistrict = validPayloadJson().replace("\"plymouth-canton\"", "\"cedar-creek-academy\"");
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(
                PLYMOUTH_SECRET, ts, bodyForOtherDistrict.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig)
                        .content(bodyForOtherDistrict))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.error").value("unauthorized"));

        assertThat(repository.snapshots).isEmpty();
    }

    @Test
    void newlineInjectedAndInvalidDistrictSlugsReturn401WithoutLoggingUntrustedValue(CapturedOutput output)
            throws Exception {
        String body = validPayloadJson();
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(PLYMOUTH_SECRET, ts, body.getBytes(StandardCharsets.UTF_8));

        for (String badHeaderSlug : List.of(
                "plymouth-canton\nFORGED_HEADER_LOG_ENTRY",
                "plymouth-canton\r\nFORGED_CRLF_LOG_ENTRY",
                "plymouth-canton\n",
                "\n",
                "Plymouth-Canton",
                "-plymouth-canton",
                "plymouth-canton-",
                "plymouth_canton",
                "a".repeat(64))) {
            mockMvc.perform(post("/api/ingest/snapshots")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, badHeaderSlug)
                            .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                            .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig)
                            .content(body))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.error").value("unauthorized"));
        }

        // Also test fallback JSON districtSlug with newline injection when X-Hydrogen-District is omitted
        String jsonInjectedBody =
                body.replace("\"districtSlug\": \"plymouth-canton\"", "\"districtSlug\": \"plymouth-canton\\nFORGED_JSON_LOG_ENTRY\"");
        String jsonInjectedSig = CountyIngestSignatureVerifier.sign(
                PLYMOUTH_SECRET, ts, jsonInjectedBody.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, jsonInjectedSig)
                        .content(jsonInjectedBody))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.error").value("unauthorized"));

        assertThat(output.getAll())
                .doesNotContain(
                        "FORGED_HEADER_LOG_ENTRY",
                        "FORGED_CRLF_LOG_ENTRY",
                        "FORGED_JSON_LOG_ENTRY",
                        "Plymouth-Canton",
                        "plymouth_canton",
                        "UNKNOWN_OR_UNCONFIGURED_DISTRICT");
        assertThat(repository.snapshots).isEmpty();
    }

    @Test
    void unsuppressedSubgroupComplementAndNullEnrollmentChronicCountReturn400() throws Exception {
        String smallSubgroupComplementBody = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 100,
                  "totalEnrollmentSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [
                    {"metricKey": "support_plan_distribution", "subgroupKey": "general_ed", "periodDate": "2026-12-12", "numerator": 95, "denominator": 100, "suppressed": false}
                  ],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        long ts = FIXED_NOW.getEpochSecond();
        String sig1 = CountyIngestSignatureVerifier.sign(
                PLYMOUTH_SECRET, ts, smallSubgroupComplementBody.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig1)
                        .content(smallSubgroupComplementBody))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.error").value("small_cell_violation"));

        String nullEnrollmentChronicBody = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": null,
                  "totalEnrollmentSuppressed": false,
                  "chronicAbsentCount": 15,
                  "chronicAbsentSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        String sig2 = CountyIngestSignatureVerifier.sign(
                PLYMOUTH_SECRET, ts, nullEnrollmentChronicBody.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(post("/api/ingest/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(CountyIngestSignatureVerifier.HEADER_DISTRICT, "plymouth-canton")
                        .header(CountyIngestSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts))
                        .header(CountyIngestSignatureVerifier.HEADER_SIGNATURE, sig2)
                        .content(nullEnrollmentChronicBody))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.error").value("small_cell_violation"));

        assertThat(repository.snapshots).isEmpty();
    }

    private static MockHttpServletRequest streamingUnknownLengthRequest(
            MockHttpServletRequest original, byte[] payload, AtomicInteger bytesRead) {
        ServletInputStream stream = new DelegatingServletInputStream(
                new FilterInputStream(new ByteArrayInputStream(payload)) {
                    @Override
                    public int read() throws IOException {
                        int b = super.read();
                        if (b != -1) {
                            bytesRead.incrementAndGet();
                        }
                        return b;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        int n = super.read(b, off, len);
                        if (n > 0) {
                            bytesRead.addAndGet(n);
                        }
                        return n;
                    }
                });
        MockHttpServletRequest streaming = new MockHttpServletRequest(
                original.getServletContext(), original.getMethod(), original.getRequestURI()) {
            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public long getContentLengthLong() {
                return -1L;
            }

            @Override
            public ServletInputStream getInputStream() {
                return stream;
            }
        };
        streaming.setServletPath(original.getServletPath());
        streaming.setPathInfo(original.getPathInfo());
        streaming.setContentType(original.getContentType());
        streaming.setCharacterEncoding(original.getCharacterEncoding());
        for (String headerName : Collections.list(original.getHeaderNames())) {
            for (String value : Collections.list(original.getHeaders(headerName))) {
                streaming.addHeader(headerName, value);
            }
        }
        return streaming;
    }

    private static String validPayloadJson() {
        return """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 16420,
                  "totalEnrollmentSuppressed": false,
                  "attendanceRateBps": 9340,
                  "attendanceRateSuppressed": false,
                  "chronicAbsentCount": 1820,
                  "chronicAbsentSuppressed": false,
                  "chronicAbsentRateBps": 1108,
                  "graduationCohortCount": 1250,
                  "graduationCohortSuppressed": false,
                  "graduationRateBps": 9520,
                  "graduationRateSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [
                    {"metricKey": "support_plan_distribution", "subgroupKey": "iep", "periodDate": "2026-12-12", "numerator": 1800, "denominator": 16420, "suppressed": false},
                    {"metricKey": "support_plan_distribution", "subgroupKey": "general_ed", "periodDate": "2026-12-12", "numerator": 14620, "denominator": 16420, "suppressed": false}
                  ],
                  "alerts": [
                    {"severity": "info", "category": "reporting", "summaryText": "Nightly aggregate snapshot verified."}
                  ],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(
            excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        CountyHubConfiguration.class,
        CountySnapshotIngestService.class,
        CountySnapshotIngestController.class
    })
    static class TestApp {

        @Bean
        Clock testClock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }

        @Bean
        StubIngestRepository stubIngestRepository() {
            return new StubIngestRepository();
        }

        @Bean
        CountyMetricsRepository stubCountyMetricsRepository() {
            return new CountyMetricsRepository() {
                @Override
                public List<CountyDistrict> findActiveDistricts() {
                    return List.of();
                }

                @Override
                public List<CountySnapshot> findLatestSnapshots() {
                    return List.of();
                }

                @Override
                public List<CountyMetricPoint> findMetricSeries(String districtSlug, String metricKey) {
                    return List.of();
                }

                @Override
                public List<CountyAlert> findActiveAlerts() {
                    return List.of();
                }
            };
        }
    }

    static final class StubIngestRepository implements CountyIngestRepository {
        final Map<String, CountyDistrict> districts = new LinkedHashMap<>();
        final Map<String, PersistCommand> snapshots = new LinkedHashMap<>();
        final Map<String, Long> snapshotIds = new LinkedHashMap<>();
        final Map<String, MetricPointUpsert> metricPoints = new LinkedHashMap<>();
        final Map<String, AlertUpsert> alerts = new LinkedHashMap<>();
        private final AtomicLong seq = new AtomicLong(1);

        StubIngestRepository() {
            reset();
        }

        void reset() {
            districts.clear();
            snapshots.clear();
            snapshotIds.clear();
            metricPoints.clear();
            alerts.clear();
            districts.put(
                    "plymouth-canton",
                    new CountyDistrict("plymouth-canton", "Plymouth-Canton Community Schools", "82100", true, null));
            districts.put(
                    "inactive-district",
                    new CountyDistrict("inactive-district", "Inactive District", "82999", false, null));
        }

        @Override
        public Optional<CountyDistrict> findDistrictBySlug(String districtSlug) {
            return Optional.ofNullable(districts.get(districtSlug));
        }

        @Override
        public PersistResult persistSnapshot(PersistCommand command) {
            CountyDistrict existing = districts.get(command.districtSlug());
            if (existing == null || !existing.active()) {
                throw new CountyIngestAuthException("district_unknown_or_inactive");
            }
            String key = command.districtSlug() + "|" + command.schoolYear() + "|" + command.snapshotDate();
            long id = snapshotIds.computeIfAbsent(key, k -> seq.incrementAndGet());
            snapshots.put(key, command);
            for (MetricPointUpsert p : command.metricPoints()) {
                metricPoints.put(command.districtSlug() + "|" + p.metricKey() + "|" + p.subgroupKey() + "|" + p.periodDate(), p);
            }
            for (AlertUpsert a : command.alerts()) {
                alerts.put(command.districtSlug() + "|" + a.category() + "|" + a.summaryText(), a);
            }
            return new PersistResult(id, command.metricPoints().size(), command.alerts().size());
        }
    }
}
