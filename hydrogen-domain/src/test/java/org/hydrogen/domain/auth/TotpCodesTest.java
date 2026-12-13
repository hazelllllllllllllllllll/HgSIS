package org.hydrogen.domain.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class TotpCodesTest {

    private static final byte[] RFC_SECRET = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);

    @Test
    void matchesTheRfc6238Sha1TestVectors() {
        // RFC 6238 Appendix B, SHA-1 column (8 digits).
        assertThat(TotpCodes.forStep(RFC_SECRET, TotpCodes.stepOf(Instant.ofEpochSecond(59)), 8)).isEqualTo("94287082");
        assertThat(TotpCodes.forStep(RFC_SECRET, TotpCodes.stepOf(Instant.ofEpochSecond(1111111109)), 8)).isEqualTo("07081804");
        assertThat(TotpCodes.forStep(RFC_SECRET, TotpCodes.stepOf(Instant.ofEpochSecond(1234567890)), 8)).isEqualTo("89005924");
        assertThat(TotpCodes.forStep(RFC_SECRET, TotpCodes.stepOf(Instant.ofEpochSecond(20000000000L)), 8)).isEqualTo("65353130");
    }

    @Test
    void sixDigitCodesAreTheLastSixDigitsAndKeepLeadingZeros() {
        assertThat(TotpCodes.at(RFC_SECRET, Instant.ofEpochSecond(59))).isEqualTo("287082");
        assertThat(TotpCodes.at(RFC_SECRET, Instant.ofEpochSecond(1111111109))).isEqualTo("081804");
    }

    @Test
    void base32RoundTripsAndMatchesRfc4648() {
        assertThat(Base32.encode("foobar".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6YTBOI");
        assertThat(new String(Base32.decode("mzxw 6ytb-oi=="), StandardCharsets.US_ASCII)).isEqualTo("foobar");
        assertThat(Base32.decode(Base32.encode(RFC_SECRET))).isEqualTo(RFC_SECRET);
    }
}
