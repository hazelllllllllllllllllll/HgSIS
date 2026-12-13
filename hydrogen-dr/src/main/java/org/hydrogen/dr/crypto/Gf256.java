package org.hydrogen.dr.crypto;

/**
 * Arithmetic in GF(2^8) with the AES reduction polynomial x^8 + x^4 + x^3 + x + 1 (0x11B).
 *
 * <p>Constant time by construction: multiplication is the bitwise "Russian peasant" loop with a fixed
 * eight iterations, where every conditional step is a mask ({@code -(bit)}) rather than a branch, and
 * there are no lookup tables, so neither timing nor cache footprint depends on the operands. Inversion
 * is {@code a^254} by a fixed square-and-multiply chain (14 multiplications), which also maps 0 to 0.
 * The JIT is not obliged to preserve this, but it has no data-dependent branch or memory index to
 * introduce one from.
 */
final class Gf256 {

    private Gf256() {}

    /** {@code a * b} in GF(256); operands are taken modulo 256. */
    static int mul(int a, int b) {
        a &= 0xFF;
        b &= 0xFF;
        int product = 0;
        for (int i = 0; i < 8; i++) {
            product ^= a & -(b & 1);           // add a when the low bit of b is set
            int carry = -((a >> 7) & 1);       // all ones when a has x^7
            a = ((a << 1) ^ (0x1B & carry)) & 0xFF;
            b >>= 1;
        }
        return product;
    }

    /** Multiplicative inverse ({@code a^254}); {@code inv(0) == 0}. */
    static int inv(int a) {
        int square = a & 0xFF;
        int result = 1;
        for (int i = 0; i < 7; i++) {          // result = a^2 * a^4 * ... * a^128 = a^254
            square = mul(square, square);
            result = mul(result, square);
        }
        return result;
    }
}
