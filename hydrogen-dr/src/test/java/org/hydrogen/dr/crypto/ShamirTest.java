package org.hydrogen.dr.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** k-of-n Shamir secret sharing over GF(256), AES polynomial 0x11B. */
class ShamirTest {

    /** Test-only RNG: hands out the given bytes in order, then zeros. Never used outside tests. */
    static final class ScriptedRandom extends SecureRandom {
        private static final long serialVersionUID = 1L;
        private final byte[] script;
        private int next;

        ScriptedRandom(int... bytes) {
            script = new byte[bytes.length];
            for (int i = 0; i < bytes.length; i++) {
                script[i] = (byte) bytes[i];
            }
        }

        @Override
        public void nextBytes(byte[] out) {
            for (int i = 0; i < out.length; i++) {
                out[i] = next < script.length ? script[next++] : 0;
            }
        }
    }

    // ---- GF(256) -------------------------------------------------------------------------------

    @Test
    void gfMultiplicationMatchesFips197AndInversesAreCorrect() {
        // FIPS-197 section 4.2 worked examples, and the standard inverse pair 0x53 / 0xCA.
        assertThat(Gf256.mul(0x57, 0x83)).isEqualTo(0xC1);
        assertThat(Gf256.mul(0x57, 0x13)).isEqualTo(0xFE);
        assertThat(Gf256.mul(0x53, 0xCA)).isEqualTo(0x01);
        assertThat(Gf256.inv(0x53)).isEqualTo(0xCA);
        for (int a = 1; a < 256; a++) {
            assertThat(Gf256.mul(a, Gf256.inv(a))).as("a=%d", a).isEqualTo(1);
            assertThat(Gf256.mul(a, 1)).isEqualTo(a);
            assertThat(Gf256.mul(a, 0)).isZero();
        }
        assertThat(Gf256.inv(0)).isZero();
        // Commutative, and distributes over xor (field addition), on a sample.
        for (int a = 0; a < 256; a += 7) {
            for (int b = 0; b < 256; b += 11) {
                assertThat(Gf256.mul(a, b)).isEqualTo(Gf256.mul(b, a));
                assertThat(Gf256.mul(a, b ^ 0x35)).isEqualTo(Gf256.mul(a, b) ^ Gf256.mul(a, 0x35));
            }
        }
    }

    // ---- known-answer vectors (hand computed, not taken from the code) ------------------------

    @Test
    void twoOfThreeKnownAnswer() {
        // f(x) = 0x01 xor 0x57*x.  0x57*2 = xtime(0x57) = 0xAE; 0x57*3 = 0xAE xor 0x57 = 0xF9.
        byte[][] shares = Shamir.split(new byte[] {0x01}, 2, 3, new ScriptedRandom(0x57));
        assertThat(shares[0]).containsExactly(0x56);
        assertThat(shares[1]).containsExactly(0xAF);
        assertThat(shares[2]).containsExactly(0xF8);
        assertThat(Shamir.combine(new int[] {2, 3}, new byte[][] {shares[1], shares[2]})).containsExactly(0x01);
    }

    @Test
    void threeOfThreeKnownAnswer() {
        // f(x) = 0x00 xor 0x01*x xor 0x01*x^2.  f(1) = 0; f(2) = 2 xor 4 = 6; f(3) = 3 xor (3*3 = 5) = 6.
        byte[][] shares = Shamir.split(new byte[] {0x00}, 3, 3, new ScriptedRandom(0x01, 0x01));
        assertThat(shares[0]).containsExactly(0x00);
        assertThat(shares[1]).containsExactly(0x06);
        assertThat(shares[2]).containsExactly(0x06);
        assertThat(Shamir.combine(new int[] {1, 2, 3}, shares)).containsExactly(0x00);
    }

    // ---- reconstruction ------------------------------------------------------------------------

    @Test
    void everyKSubsetReconstructsForEveryShapeUpToEightShares() {
        SecureRandom rng = new SecureRandom();
        for (int n = 2; n <= Shamir.MAX_SHARES; n++) {
            for (int k = 2; k <= n; k++) {
                byte[] secret = new byte[32];
                rng.nextBytes(secret);
                byte[][] shares = Shamir.split(secret, k, n, rng);
                for (int[] subset : subsets(n, k)) {
                    int[] xs = new int[k];
                    byte[][] ys = new byte[k][];
                    for (int i = 0; i < k; i++) {
                        xs[i] = subset[i] + 1;
                        ys[i] = shares[subset[i]];
                    }
                    assertThat(Shamir.combine(xs, ys)).as("k=%d n=%d", k, n).isEqualTo(secret);
                }
            }
        }
    }

    @Test
    void kMinusOneSharesAreConsistentWithEverySecretByte() {
        // k = 2: for x = 1 the share is s xor c. Walking c over all 256 values, the share takes every value
        // exactly once whatever the secret is, so one share alone says nothing about s.
        for (int secret : new int[] {0x00, 0xA5, 0xFF}) {
            Set<Integer> seen = new HashSet<>();
            for (int c = 0; c < 256; c++) {
                seen.add(Shamir.split(new byte[] {(byte) secret}, 2, 2, new ScriptedRandom(c))[0][0] & 0xFF);
            }
            assertThat(seen).as("secret %02x", secret).hasSize(256);
        }

        // k = 3: fix two shares. For each of the 256 candidate secrets there is exactly one degree-2
        // polynomial through (0, s), (1, y1), (2, y2); its third share reconstructs s. Every secret is
        // equally consistent with the two shares, and each gives a distinct third share.
        byte[][] two = Shamir.split(new byte[] {0x42}, 3, 3, new SecureRandom());
        Set<Integer> thirds = new HashSet<>();
        for (int s = 0; s < 256; s++) {
            byte y3 = Shamir.interpolate(new int[] {0, 1, 2},
                    new byte[][] {{(byte) s}, two[0], two[1]}, 3)[0];
            thirds.add(y3 & 0xFF);
            assertThat(Shamir.combine(new int[] {1, 2, 3}, new byte[][] {two[0], two[1], {y3}}))
                    .containsExactly(s);
        }
        assertThat(thirds).hasSize(256);
    }

    // ---- rejection -----------------------------------------------------------------------------

    @Test
    void badThresholdsAndShareCountsAreRejected() {
        byte[] secret = new byte[32];
        SecureRandom rng = new SecureRandom();
        assertThatThrownBy(() -> Shamir.split(secret, 1, 3, rng)).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> Shamir.split(secret, 4, 3, rng)).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> Shamir.split(secret, 2, 9, rng)).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> Shamir.split(secret, 0, 0, rng)).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> Shamir.split(new byte[0], 2, 3, rng)).isInstanceOf(EnvelopeCryptoException.class);
    }

    @Test
    void duplicateZeroAndOutOfRangeXCoordinatesAreRejected() {
        byte[][] s = Shamir.split(new byte[] {1, 2, 3}, 2, 3, new SecureRandom());
        assertThatThrownBy(() -> Shamir.combine(new int[] {1, 1}, new byte[][] {s[0], s[0]}))
                .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("distinct");
        assertThatThrownBy(() -> Shamir.combine(new int[] {0, 1}, new byte[][] {s[0], s[1]}))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> Shamir.combine(new int[] {1, 9}, new byte[][] {s[0], s[1]}))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> Shamir.combine(new int[] {-1, 2}, new byte[][] {s[0], s[1]}))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> Shamir.combine(new int[] {1, 2}, new byte[][] {s[0], {1}}))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> Shamir.combine(new int[] {1}, new byte[][] {s[0]}))
                .isInstanceOf(EnvelopeCryptoException.class);
    }

    private static List<int[]> subsets(int n, int k) {
        List<int[]> out = new ArrayList<>();
        collect(0, n, new int[k], 0, out);
        return out;
    }

    private static void collect(int start, int n, int[] acc, int depth, List<int[]> out) {
        if (depth == acc.length) {
            out.add(acc.clone());
            return;
        }
        for (int i = start; i < n; i++) {
            acc[depth] = i;
            collect(i + 1, n, acc, depth + 1, out);
        }
    }
}
