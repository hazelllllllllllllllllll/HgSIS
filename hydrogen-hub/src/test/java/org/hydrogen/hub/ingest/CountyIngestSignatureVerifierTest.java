package org.hydrogen.hub.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.hydrogen.hub.ingest.CountyIngestSignatureVerifier.VerificationStatus;
import org.junit.jupiter.api.Test;

class CountyIngestSignatureVerifierTest {

    private static final String SECRET = "whsec_plymouth_canton_0123456789abcdef0123456789";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-13T15:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Test
    void acceptsValidSignatureMatchingWebhookSignerWireFormat() {
        CountyIngestSignatureVerifier verifier = new CountyIngestSignatureVerifier(
                Map.of("plymouth-canton", SECRET), FIXED_CLOCK, Duration.ofMinutes(5));
        byte[] body = "{\"districtSlug\":\"plymouth-canton\",\"totalEnrollment\":16420}"
                .getBytes(StandardCharsets.UTF_8);
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(SECRET, ts, body);

        assertThat(sig).startsWith("sha256=").hasSize(7 + 64);
        assertThat(verifier.verify("plymouth-canton", Long.toString(ts), sig, body))
                .isEqualTo(VerificationStatus.VALID);
    }

    @Test
    void acceptsBoundaryTimestampsWithinFiveMinutesAndRejectsBeyond() {
        CountyIngestSignatureVerifier verifier = new CountyIngestSignatureVerifier(
                Map.of("plymouth-canton", SECRET), FIXED_CLOCK, Duration.ofMinutes(5));
        byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        long now = FIXED_NOW.getEpochSecond();

        // Exact boundaries (-300s and +300s) MUST pass
        assertThat(verifier.verify(
                        "plymouth-canton",
                        Long.toString(now - 300),
                        CountyIngestSignatureVerifier.sign(SECRET, now - 300, body),
                        body))
                .isEqualTo(VerificationStatus.VALID);
        assertThat(verifier.verify(
                        "plymouth-canton",
                        Long.toString(now + 300),
                        CountyIngestSignatureVerifier.sign(SECRET, now + 300, body),
                        body))
                .isEqualTo(VerificationStatus.VALID);

        // Stale (-301s) and future (+301s) MUST fail replay guard
        assertThat(verifier.verify(
                        "plymouth-canton",
                        Long.toString(now - 301),
                        CountyIngestSignatureVerifier.sign(SECRET, now - 301, body),
                        body))
                .isEqualTo(VerificationStatus.TIMESTAMP_OUTSIDE_WINDOW);
        assertThat(verifier.verify(
                        "plymouth-canton",
                        Long.toString(now + 301),
                        CountyIngestSignatureVerifier.sign(SECRET, now + 301, body),
                        body))
                .isEqualTo(VerificationStatus.TIMESTAMP_OUTSIDE_WINDOW);
    }

    @Test
    void rejectsTamperedBodyTamperedTimestampAndWrongSecret() {
        CountyIngestSignatureVerifier verifier = new CountyIngestSignatureVerifier(
                Map.of(
                        "plymouth-canton", SECRET,
                        "oakwood-public", "whsec_oakwood_different_secret_9876543210fedcba"),
                FIXED_CLOCK,
                Duration.ofMinutes(5));
        byte[] original = "{\"totalEnrollment\":16420}".getBytes(StandardCharsets.UTF_8);
        byte[] tampered = "{\"totalEnrollment\":16421}".getBytes(StandardCharsets.UTF_8);
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(SECRET, ts, original);

        assertThat(verifier.verify("plymouth-canton", Long.toString(ts), sig, tampered))
                .isEqualTo(VerificationStatus.SIGNATURE_MISMATCH);
        assertThat(verifier.verify("plymouth-canton", Long.toString(ts + 1), sig, original))
                .isEqualTo(VerificationStatus.SIGNATURE_MISMATCH);
        assertThat(verifier.verify("oakwood-public", Long.toString(ts), sig, original))
                .isEqualTo(VerificationStatus.SIGNATURE_MISMATCH);
    }

    @Test
    void failsClosedForUnknownDistrictBlankSecretAndMalformedHeaders() {
        CountyIngestSignatureVerifier verifier = new CountyIngestSignatureVerifier(
                Map.of("plymouth-canton", SECRET, "blank-district", "   "),
                FIXED_CLOCK,
                Duration.ofMinutes(5));
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        long ts = FIXED_NOW.getEpochSecond();
        String sig = CountyIngestSignatureVerifier.sign(SECRET, ts, body);

        assertThat(verifier.verify("unknown-district", Long.toString(ts), sig, body))
                .isEqualTo(VerificationStatus.UNKNOWN_OR_UNCONFIGURED_DISTRICT);
        assertThat(verifier.verify("blank-district", Long.toString(ts), sig, body))
                .isEqualTo(VerificationStatus.UNKNOWN_OR_UNCONFIGURED_DISTRICT);
        assertThat(verifier.verify(null, Long.toString(ts), sig, body))
                .isEqualTo(VerificationStatus.UNKNOWN_OR_UNCONFIGURED_DISTRICT);

        assertThat(verifier.verify("plymouth-canton", null, sig, body))
                .isEqualTo(VerificationStatus.MALFORMED_TIMESTAMP);
        assertThat(verifier.verify("plymouth-canton", "-100", sig, body))
                .isEqualTo(VerificationStatus.MALFORMED_TIMESTAMP);
        assertThat(verifier.verify("plymouth-canton", "not-a-number", sig, body))
                .isEqualTo(VerificationStatus.MALFORMED_TIMESTAMP);

        assertThat(verifier.verify("plymouth-canton", Long.toString(ts), null, body))
                .isEqualTo(VerificationStatus.MALFORMED_SIGNATURE);
        assertThat(verifier.verify("plymouth-canton", Long.toString(ts), "md5=" + "a".repeat(64), body))
                .isEqualTo(VerificationStatus.MALFORMED_SIGNATURE);
        assertThat(verifier.verify("plymouth-canton", Long.toString(ts), "sha256=short", body))
                .isEqualTo(VerificationStatus.MALFORMED_SIGNATURE);
        assertThat(verifier.verify("plymouth-canton", Long.toString(ts), "sha256=" + "z".repeat(64), body))
                .isEqualTo(VerificationStatus.MALFORMED_SIGNATURE);
    }

    @Test
    void toStringNeverExposesConfiguredSecrets() {
        CountyIngestProperties props = new CountyIngestProperties();
        props.setSecrets(Map.of("plymouth-canton", SECRET));
        CountyIngestSignatureVerifier verifier = new CountyIngestSignatureVerifier(props, FIXED_CLOCK);

        assertThat(props.toString()).doesNotContain(SECRET);
        assertThat(verifier.toString()).doesNotContain(SECRET);
    }
}
