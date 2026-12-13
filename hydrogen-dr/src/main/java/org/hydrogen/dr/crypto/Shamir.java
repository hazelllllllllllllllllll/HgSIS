package org.hydrogen.dr.crypto;

import java.security.SecureRandom;

/**
 * k-of-n Shamir secret sharing over {@link Gf256}, byte by byte. Share {@code i} is the value at
 * {@code x = i + 1} of a random polynomial of degree {@code k - 1} whose constant term is the secret byte.
 * Any {@code k} shares determine the polynomial; any {@code k - 1} are consistent with every possible secret.
 *
 * <p>Coefficients come from the caller's {@link SecureRandom} (production passes a real one; the overload
 * exists so tests can feed fixed vectors) and are wiped after use. Package-private: callers go through
 * {@link SplitCustodyEscrow}, which adds integrity, commitments and anchors.
 */
final class Shamir {

    static final int MIN_THRESHOLD = 2;
    static final int MAX_SHARES = 8;

    private Shamir() {}

    /** @return {@code n} shares; {@code shares[i]} belongs to {@code x = i + 1}. */
    static byte[][] split(byte[] secret, int k, int n, SecureRandom random) {
        if (secret == null || secret.length == 0) {
            throw new EnvelopeCryptoException("Nothing to split");
        }
        if (k < MIN_THRESHOLD || n > MAX_SHARES || k > n) {
            throw new EnvelopeCryptoException("Escrow needs 2 <= k <= n <= " + MAX_SHARES);
        }
        byte[][] coefficients = new byte[k - 1][secret.length];
        try {
            for (byte[] c : coefficients) {
                random.nextBytes(c);
            }
            byte[][] shares = new byte[n][secret.length];
            for (int i = 0; i < n; i++) {
                int x = i + 1;
                for (int b = 0; b < secret.length; b++) {
                    // Horner: (((c[k-2] x + c[k-3]) x + ...) x + c[0]) x + secret
                    int y = 0;
                    for (int c = k - 2; c >= 0; c--) {
                        y = Gf256.mul(y, x) ^ (coefficients[c][b] & 0xFF);
                    }
                    shares[i][b] = (byte) (Gf256.mul(y, x) ^ (secret[b] & 0xFF));
                }
            }
            return shares;
        } finally {
            for (byte[] c : coefficients) {
                KeyMaterialZeroizer.wipe(c);
            }
        }
    }

    /** Reconstructs the secret from at least two shares at distinct x in 1..{@value #MAX_SHARES}. */
    static byte[] combine(int[] xs, byte[][] ys) {
        if (xs == null || ys == null || xs.length != ys.length || xs.length < MIN_THRESHOLD) {
            throw new EnvelopeCryptoException("At least " + MIN_THRESHOLD + " shares are required");
        }
        for (int x : xs) {
            if (x < 1 || x > MAX_SHARES) {
                throw new EnvelopeCryptoException("Share x-coordinate out of range");
            }
        }
        return interpolate(xs, ys, 0);
    }

    /**
     * Lagrange interpolation of the points {@code (xs[i], ys[i])} evaluated at {@code at}. x-coordinates
     * must be distinct values in 0..255 (0 is allowed here only so tests can pin the secret term).
     */
    static byte[] interpolate(int[] xs, byte[][] ys, int at) {
        int len = ys[0] == null ? 0 : ys[0].length;
        if (len == 0) {
            throw new EnvelopeCryptoException("Empty share");
        }
        for (int i = 0; i < xs.length; i++) {
            if (xs[i] < 0 || xs[i] > 255) {
                throw new EnvelopeCryptoException("Share x-coordinate out of range");
            }
            if (ys[i] == null || ys[i].length != len) {
                throw new EnvelopeCryptoException("Shares have different lengths");
            }
            for (int j = 0; j < i; j++) {
                if (xs[i] == xs[j]) {
                    throw new EnvelopeCryptoException("Share x-coordinates must be distinct");
                }
            }
        }
        byte[] out = new byte[len];
        for (int i = 0; i < xs.length; i++) {
            // l_i(at) = prod_{j != i} (at - x_j) / (x_i - x_j); subtraction is xor in GF(2^8).
            int num = 1;
            int den = 1;
            for (int j = 0; j < xs.length; j++) {
                if (j != i) { // branches on public share positions only, never on share or secret bytes
                    num = Gf256.mul(num, at ^ xs[j]);
                    den = Gf256.mul(den, xs[i] ^ xs[j]);
                }
            }
            int basis = Gf256.mul(num, Gf256.inv(den));
            for (int b = 0; b < len; b++) {
                out[b] ^= (byte) Gf256.mul(basis, ys[i][b]);
            }
        }
        return out;
    }
}
