package org.hydrogen.domain.auth.webauthn;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.EdECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.EdECPoint;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Synthetic pure-Java 25 FIDO2/WebAuthn authenticator for automated unit and integration tests.
 * Generates real ES256 ({@code -7}), RS256 ({@code -257}), and EdDSA ({@code -8}) keypairs and signs
 * standards-compliant registration and assertion payloads.
 */
final class WebAuthnTestAuthenticator {

    private static final SecureRandom RANDOM = new SecureRandom();

    final int coseAlgorithm;
    final KeyPair keyPair;
    final byte[] credentialId;
    final UUID aaguid;
    final byte[] cosePublicKeyBytes;

    private WebAuthnTestAuthenticator(int coseAlgorithm, KeyPair keyPair, byte[] credentialId, UUID aaguid, byte[] cosePublicKeyBytes) {
        this.coseAlgorithm = coseAlgorithm;
        this.keyPair = keyPair;
        this.credentialId = credentialId;
        this.aaguid = aaguid;
        this.cosePublicKeyBytes = cosePublicKeyBytes;
    }

    static WebAuthnTestAuthenticator createEs256() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = gen.generateKeyPair();
        ECPublicKey pub = (ECPublicKey) kp.getPublic();
        Map<Object, Object> cose = new LinkedHashMap<>();
        cose.put(1L, 2L);
        cose.put(3L, (long) CosePublicKey.ALG_ES256);
        cose.put(-1L, 1L);
        cose.put(-2L, toFixedUnsigned(pub.getW().getAffineX(), 32));
        cose.put(-3L, toFixedUnsigned(pub.getW().getAffineY(), 32));
        return new WebAuthnTestAuthenticator(
                CosePublicKey.ALG_ES256, kp, randomBytes(32),
                UUID.fromString("2fc0579f-8113-47ea-b116-bb5a8db9202a"), encodeCbor(cose));
    }

    static WebAuthnTestAuthenticator createRs256(int keyBits) throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(keyBits);
        KeyPair kp = gen.generateKeyPair();
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
        Map<Object, Object> cose = new LinkedHashMap<>();
        cose.put(1L, 3L);
        cose.put(3L, (long) CosePublicKey.ALG_RS256);
        cose.put(-1L, toUnsigned(pub.getModulus()));
        cose.put(-2L, toUnsigned(pub.getPublicExponent()));
        return new WebAuthnTestAuthenticator(
                CosePublicKey.ALG_RS256, kp, randomBytes(32),
                UUID.fromString("cb69481e-8ff7-4039-93ec-0a2729a154a8"), encodeCbor(cose));
    }

    static WebAuthnTestAuthenticator createEd25519() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("Ed25519");
        KeyPair kp = gen.generateKeyPair();
        EdECPublicKey pub = (EdECPublicKey) kp.getPublic();
        EdECPoint pt = pub.getPoint();
        byte[] yBe = toFixedUnsigned(pt.getY(), 32);
        byte[] encoded = new byte[32];
        for (int i = 0; i < 32; i++) {
            encoded[i] = yBe[31 - i];
        }
        if (pt.isXOdd()) {
            encoded[31] |= (byte) 0x80;
        }
        Map<Object, Object> cose = new LinkedHashMap<>();
        cose.put(1L, 1L);
        cose.put(3L, (long) CosePublicKey.ALG_EDDSA);
        cose.put(-1L, 6L);
        cose.put(-2L, encoded);
        return new WebAuthnTestAuthenticator(
                CosePublicKey.ALG_EDDSA, kp, randomBytes(32),
                UUID.fromString("fbfc3007-154e-4ecc-8c0b-6e020557d7bd"), encodeCbor(cose));
    }

    record RegistrationArtifacts(byte[] clientDataJson, byte[] attestationObject, byte[] credentialId) {}

    record AssertionArtifacts(byte[] clientDataJson, byte[] authenticatorData, byte[] signature) {}

    RegistrationArtifacts buildRegistration(
            String challenge, String rpId, String origin, int flags, long signCount) throws IOException {
        return buildRegistration(challenge, rpId, origin, flags, signCount, null);
    }

    RegistrationArtifacts buildRegistration(
            String challenge, String rpId, String origin, int flags, long signCount, Map<Object, Object> extensions) throws IOException {
        byte[] clientData = clientDataJson("webauthn.create", challenge, origin, false);
        ByteArrayOutputStream auth = new ByteArrayOutputStream();
        auth.write(WebAuthnVerifier.sha256(rpId.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)));
        int effectiveFlags = flags | AuthenticatorData.FLAG_AT | (extensions != null ? AuthenticatorData.FLAG_ED : 0);
        auth.write(effectiveFlags & 0xFF);
        auth.write(uint32(signCount));
        ByteBuffer uuidBuf = ByteBuffer.allocate(16);
        uuidBuf.putLong(aaguid.getMostSignificantBits()).putLong(aaguid.getLeastSignificantBits());
        auth.write(uuidBuf.array());
        auth.write((credentialId.length >>> 8) & 0xFF);
        auth.write(credentialId.length & 0xFF);
        auth.write(credentialId);
        auth.write(cosePublicKeyBytes);
        if (extensions != null) {
            auth.write(encodeCbor(extensions));
        }

        Map<Object, Object> attObj = new LinkedHashMap<>();
        attObj.put("fmt", "none");
        attObj.put("attStmt", Map.of());
        attObj.put("authData", auth.toByteArray());
        return new RegistrationArtifacts(clientData, encodeCbor(attObj), credentialId.clone());
    }

    AssertionArtifacts buildAssertion(
            String challenge, String rpId, String origin, int flags, long signCount) throws Exception {
        return buildAssertion(challenge, rpId, origin, flags, signCount, false);
    }

    AssertionArtifacts buildAssertion(
            String challenge, String rpId, String origin, int flags, long signCount, boolean crossOrigin) throws Exception {
        byte[] clientData = clientDataJson("webauthn.get", challenge, origin, crossOrigin);
        ByteArrayOutputStream auth = new ByteArrayOutputStream();
        auth.write(WebAuthnVerifier.sha256(rpId.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)));
        auth.write(flags & 0xFF);
        auth.write(uint32(signCount));
        byte[] authData = auth.toByteArray();

        byte[] clientDataHash = WebAuthnVerifier.sha256(clientData);
        byte[] signed = new byte[authData.length + clientDataHash.length];
        System.arraycopy(authData, 0, signed, 0, authData.length);
        System.arraycopy(clientDataHash, 0, signed, authData.length, clientDataHash.length);

        String jcaAlg = switch (coseAlgorithm) {
            case CosePublicKey.ALG_ES256 -> "SHA256withECDSA";
            case CosePublicKey.ALG_RS256 -> "SHA256withRSA";
            case CosePublicKey.ALG_EDDSA -> "Ed25519";
            default -> throw new IllegalStateException("Unknown alg: " + coseAlgorithm);
        };
        Signature sig = Signature.getInstance(jcaAlg);
        sig.initSign(keyPair.getPrivate());
        sig.update(signed);
        return new AssertionArtifacts(clientData, authData, sig.sign());
    }

    static byte[] clientDataJson(String type, String challenge, String origin, boolean crossOrigin) {
        String json = "{\"type\":\"" + type + "\",\"challenge\":\"" + challenge + "\",\"origin\":\""
                + origin + "\",\"crossOrigin\":" + crossOrigin + "}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] encodeCbor(Object value) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeCbor(out, value);
        return out.toByteArray();
    }

    private static void writeCbor(ByteArrayOutputStream out, Object value) throws IOException {
        if (value == null) {
            out.write((7 << 5) | 22);
        } else if (value instanceof Boolean b) {
            out.write((7 << 5) | (b ? 21 : 20));
        } else if (value instanceof Number n) {
            long v = n.longValue();
            if (v >= 0) {
                writeCborHeader(out, 0, v);
            } else {
                writeCborHeader(out, 1, -1L - v);
            }
        } else if (value instanceof byte[] bytes) {
            writeCborHeader(out, 2, bytes.length);
            out.write(bytes);
        } else if (value instanceof String s) {
            byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
            writeCborHeader(out, 3, utf8.length);
            out.write(utf8);
        } else if (value instanceof Map<?, ?> map) {
            writeCborHeader(out, 5, map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                writeCbor(out, entry.getKey());
                writeCbor(out, entry.getValue());
            }
        } else {
            throw new IllegalArgumentException("Unsupported test CBOR type: " + value.getClass());
        }
    }

    private static void writeCborHeader(ByteArrayOutputStream out, int major, long value) {
        int prefix = major << 5;
        if (value < 24) {
            out.write(prefix | (int) value);
        } else if (value <= 0xFFL) {
            out.write(prefix | 24);
            out.write((int) value);
        } else if (value <= 0xFFFFL) {
            out.write(prefix | 25);
            out.write((int) (value >>> 8));
            out.write((int) value);
        } else if (value <= 0xFFFFFFFFL) {
            out.write(prefix | 26);
            out.write((int) (value >>> 24));
            out.write((int) (value >>> 16));
            out.write((int) (value >>> 8));
            out.write((int) value);
        } else {
            out.write(prefix | 27);
            for (int shift = 56; shift >= 0; shift -= 8) {
                out.write((int) (value >>> shift));
            }
        }
    }

    private static byte[] uint32(long v) {
        return new byte[] {
            (byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v
        };
    }

    private static byte[] toFixedUnsigned(BigInteger value, int size) {
        byte[] raw = toUnsigned(value);
        if (raw.length == size) {
            return raw;
        }
        if (raw.length > size) {
            throw new IllegalArgumentException("BigInteger exceeds " + size + " bytes");
        }
        byte[] padded = new byte[size];
        System.arraycopy(raw, 0, padded, size - raw.length, raw.length);
        return padded;
    }

    private static byte[] toUnsigned(BigInteger value) {
        byte[] raw = value.toByteArray();
        if (raw.length > 1 && raw[0] == 0) {
            return Arrays.copyOfRange(raw, 1, raw.length);
        }
        return raw;
    }

    private static byte[] randomBytes(int len) {
        byte[] b = new byte[len];
        RANDOM.nextBytes(b);
        return b;
    }
}
