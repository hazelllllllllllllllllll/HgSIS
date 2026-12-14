package org.hydrogen.domain.auth.webauthn;

import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EdECPoint;
import java.security.spec.EdECPublicKeySpec;
import java.security.spec.EllipticCurve;
import java.security.spec.NamedParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Map;

/**
 * Pure-Java 25 COSE_Key (RFC 8152 / RFC 9053) parser producing JCA {@link PublicKey} instances for the three
 * supported WebAuthn algorithms:
 * <ul>
 *   <li>{@value #ALG_ES256} (ES256 — ECDSA w/ SHA-256 on P-256 / {@code secp256r1})</li>
 *   <li>{@value #ALG_EDDSA} (EdDSA — Ed25519)</li>
 *   <li>{@value #ALG_RS256} (RS256 — RSASSA-PKCS1-v1_5 w/ SHA-256, RSA modulus &ge; 2048 bits)</li>
 * </ul>
 */
public record CosePublicKey(int algorithm, PublicKey publicKey, byte[] rawCoseBytes) {

    public static final int ALG_ES256 = -7;
    public static final int ALG_EDDSA = -8;
    public static final int ALG_RS256 = -257;

    private static final long KEY_KTY = 1L;
    private static final long KEY_ALG = 3L;
    private static final long KEY_CRV_OR_N = -1L;
    private static final long KEY_X_OR_E = -2L;
    private static final long KEY_Y = -3L;

    private static final long KTY_OKP = 1L;
    private static final long KTY_EC2 = 2L;
    private static final long KTY_RSA = 3L;

    private static final long CRV_P256 = 1L;
    private static final long CRV_ED25519 = 6L;

    private static final int MIN_RSA_BITS = 2048;
    private static final int MAX_RSA_BITS = 8192;
    private static final BigInteger MIN_RSA_EXPONENT = BigInteger.valueOf(65537L);
    private static final BigInteger ED25519_PRIME = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));

    private static final ECParameterSpec P256_SPEC = loadP256Spec();

    public CosePublicKey {
        rawCoseBytes = rawCoseBytes == null ? new byte[0] : rawCoseBytes.clone();
    }

    @Override
    public byte[] rawCoseBytes() {
        return rawCoseBytes.clone();
    }

    /** Parses a standalone COSE_Key CBOR byte array into a validated JCA {@link PublicKey}. */
    public static CosePublicKey parse(byte[] coseBytes) {
        if (coseBytes == null || coseBytes.length == 0 || coseBytes.length > 2048) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "COSE public key bytes out of range");
        }
        Object decoded = MinimalCborDecoder.decodeExact(coseBytes);
        return fromMap(decoded, coseBytes);
    }

    static CosePublicKey fromMap(Object decoded, byte[] rawCoseBytes) {
        if (!(decoded instanceof Map<?, ?> map)) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "COSE public key must be a CBOR map");
        }
        long kty = requireLong(map, KEY_KTY, "kty");
        long alg = requireLong(map, KEY_ALG, "alg");

        if (alg == ALG_ES256) {
            if (kty != KTY_EC2) {
                throw new WebAuthnException(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM, "ES256 requires EC2 key type");
            }
            return new CosePublicKey(ALG_ES256, parseEs256(map), rawCoseBytes);
        }
        if (alg == ALG_RS256) {
            if (kty != KTY_RSA) {
                throw new WebAuthnException(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM, "RS256 requires RSA key type");
            }
            return new CosePublicKey(ALG_RS256, parseRs256(map), rawCoseBytes);
        }
        if (alg == ALG_EDDSA) {
            if (kty != KTY_OKP) {
                throw new WebAuthnException(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM, "EdDSA requires OKP key type");
            }
            return new CosePublicKey(ALG_EDDSA, parseEd25519(map), rawCoseBytes);
        }
        throw new WebAuthnException(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM, "Unsupported COSE algorithm: " + alg);
    }

    /** Returns the JDK JCA Signature algorithm name for this COSE key. */
    public String jcaSignatureAlgorithm() {
        return switch (algorithm) {
            case ALG_ES256 -> "SHA256withECDSA";
            case ALG_RS256 -> "SHA256withRSA";
            case ALG_EDDSA -> "Ed25519";
            default -> throw new WebAuthnException(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM,
                    "Unsupported COSE algorithm: " + algorithm);
        };
    }

    private static PublicKey parseEs256(Map<?, ?> map) {
        long crv = requireLong(map, KEY_CRV_OR_N, "crv");
        if (crv != CRV_P256) {
            throw new WebAuthnException(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM, "ES256 requires P-256 curve");
        }
        byte[] xBytes = requireBytes(map, KEY_X_OR_E, "x");
        byte[] yBytes = requireBytes(map, KEY_Y, "y");
        if (xBytes.length != 32 || yBytes.length != 32) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "P-256 coordinates must be 32 bytes each");
        }
        BigInteger x = new BigInteger(1, xBytes);
        BigInteger y = new BigInteger(1, yBytes);
        validateOnP256Curve(x, y);
        try {
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), P256_SPEC));
        } catch (GeneralSecurityException e) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Invalid ES256 public key", e);
        }
    }

    private static void validateOnP256Curve(BigInteger x, BigInteger y) {
        EllipticCurve curve = P256_SPEC.getCurve();
        BigInteger p = ((ECFieldFp) curve.getField()).getP();
        if (x.signum() < 0 || x.compareTo(p) >= 0 || y.signum() < 0 || y.compareTo(p) >= 0) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "EC coordinate outside field prime");
        }
        BigInteger lhs = y.multiply(y).mod(p);
        BigInteger rhs = x.pow(3).add(curve.getA().multiply(x)).add(curve.getB()).mod(p);
        if (!lhs.equals(rhs)) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "EC point is not on P-256 curve");
        }
    }

    private static PublicKey parseRs256(Map<?, ?> map) {
        byte[] nBytes = requireBytes(map, KEY_CRV_OR_N, "n");
        byte[] eBytes = requireBytes(map, KEY_X_OR_E, "e");
        if (nBytes.length == 0 || eBytes.length == 0) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "RSA key parameters must be non-empty");
        }
        BigInteger modulus = new BigInteger(1, nBytes);
        BigInteger exponent = new BigInteger(1, eBytes);
        int bits = modulus.bitLength();
        if (bits < MIN_RSA_BITS || bits > MAX_RSA_BITS) {
            throw new WebAuthnException(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM,
                    "RSA modulus must be between " + MIN_RSA_BITS + " and " + MAX_RSA_BITS + " bits");
        }
        if (exponent.compareTo(MIN_RSA_EXPONENT) < 0 || !exponent.testBit(0)) {
            throw new WebAuthnException(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM,
                    "RSA public exponent must be odd and >= 65537");
        }
        try {
            return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
        } catch (GeneralSecurityException e) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Invalid RS256 public key", e);
        }
    }

    private static PublicKey parseEd25519(Map<?, ?> map) {
        long crv = requireLong(map, KEY_CRV_OR_N, "crv");
        if (crv != CRV_ED25519) {
            throw new WebAuthnException(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM, "EdDSA requires Ed25519 curve");
        }
        byte[] xBytes = requireBytes(map, KEY_X_OR_E, "x");
        if (xBytes.length != 32) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Ed25519 public key must be 32 bytes");
        }
        // RFC 8032 little-endian encoding: highest bit of byte 31 is xOdd; remaining 255 bits are little-endian y.
        byte[] copy = Arrays.copyOf(xBytes, 32);
        boolean xOdd = (copy[31] & 0x80) != 0;
        copy[31] &= 0x7F;
        byte[] yBigEndian = new byte[32];
        for (int i = 0; i < 32; i++) {
            yBigEndian[i] = copy[31 - i];
        }
        BigInteger y = new BigInteger(1, yBigEndian);
        if (y.compareTo(ED25519_PRIME) >= 0) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Ed25519 y coordinate outside field prime");
        }
        try {
            EdECPoint point = new EdECPoint(xOdd, y);
            return KeyFactory.getInstance("EdDSA").generatePublic(new EdECPublicKeySpec(NamedParameterSpec.ED25519, point));
        } catch (GeneralSecurityException e) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Invalid Ed25519 public key", e);
        }
    }

    private static long requireLong(Map<?, ?> map, long key, String name) {
        Object val = map.get(key);
        if (!(val instanceof Long l)) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Missing or non-integer COSE parameter: " + name);
        }
        return l;
    }

    private static byte[] requireBytes(Map<?, ?> map, long key, String name) {
        Object val = map.get(key);
        if (!(val instanceof byte[] b)) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Missing or non-bytes COSE parameter: " + name);
        }
        return b;
    }

    private static ECParameterSpec loadP256Spec() {
        try {
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec("secp256r1"));
            return params.getParameterSpec(ECParameterSpec.class);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("JDK does not support EC secp256r1", e);
        }
    }
}
