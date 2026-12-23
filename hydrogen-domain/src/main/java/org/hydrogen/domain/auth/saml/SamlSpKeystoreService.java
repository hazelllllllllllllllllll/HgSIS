package org.hydrogen.domain.auth.saml;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import org.hydrogen.domain.auth.AuthSecrets;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * Pure-JDK RSA-2048 Service Provider keypair generator, RFC 5280 X.509v3 self-signed certificate builder,
 * PEM validator, and AES-256-GCM sealer backed by {@link AuthSecrets}.
 *
 * <p>Generates standards-compliant X.509v3 certificates using explicit ASN.1 DER encoding and standard
 * {@code java.security.*} APIs with zero external cryptography dependencies and zero internal JDK packages.
 */
@Service
public class SamlSpKeystoreService {

    private static final int RSA_KEY_BITS = 2048;
    private static final Duration CERT_VALIDITY = Duration.ofDays(365L * 3);
    private static final Duration CLOCK_SKEW_CUSHION = Duration.ofMinutes(5);
    private static final int MAX_CN_LENGTH = 64;

    private static final String PEM_CERT_HEADER = "-----BEGIN CERTIFICATE-----";
    private static final String PEM_CERT_FOOTER = "-----END CERTIFICATE-----";
    private static final String PEM_KEY_HEADER = "-----BEGIN PRIVATE KEY-----";
    private static final String PEM_KEY_FOOTER = "-----END PRIVATE KEY-----";

    // Standard DER-encoded OID values (without tag/length)
    /** 1.2.840.113549.1.1.11 (sha256WithRSAEncryption). */
    private static final byte[] OID_SHA256_WITH_RSA = {
        0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B
    };
    /** 2.5.4.3 (commonName). */
    private static final byte[] OID_COMMON_NAME = {0x55, 0x04, 0x03};
    /** 2.5.4.10 (organizationName). */
    private static final byte[] OID_ORGANIZATION = {0x55, 0x04, 0x0A};
    /** 2.5.29.19 (basicConstraints). */
    private static final byte[] OID_BASIC_CONSTRAINTS = {0x55, 0x1D, 0x13};
    /** 2.5.29.15 (keyUsage). */
    private static final byte[] OID_KEY_USAGE = {0x55, 0x1D, 0x0F};

    private static final DateTimeFormatter UTC_TIME_FMT =
            DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'", Locale.ROOT);
    private static final DateTimeFormatter GEN_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'", Locale.ROOT);

    private static final Base64.Encoder PEM_ENCODER =
            Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII));
    private static final HexFormat LOWER_HEX = HexFormat.of();

    private final AuthSecrets secrets;
    private final SecureRandom random;
    private final Clock clock;

    /** Result of generating a fresh SAML 2.0 SP signing/decryption keypair. */
    public record GeneratedSpKeypair(
            String spX509CertPem,
            String spPrivateKeyPem,
            byte[] spPrivateKeyCiphertext,
            String spKeyFingerprintSha256) {}

    @Autowired
    public SamlSpKeystoreService(ObjectProvider<AuthSecrets> secretsProvider, Environment environment) {
        this(resolveSecrets(secretsProvider, environment), new SecureRandom(), Clock.systemUTC());
    }

    public SamlSpKeystoreService(AuthSecrets secrets) {
        this(secrets, new SecureRandom(), Clock.systemUTC());
    }

    SamlSpKeystoreService(AuthSecrets secrets, SecureRandom random, Clock clock) {
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.random = Objects.requireNonNull(random, "random");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Generates a fresh RSA-2048 keypair and 3-year self-signed X.509v3 SP certificate, then seals the
     * PKCS#8 private key PEM under {@link AuthSecrets#samlSpPrivateKeyContext(String, String)}.
     */
    public GeneratedSpKeypair generateSpKeypair(String districtSlug, String registrationSlug, String spEntityId) {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(registrationSlug, "registrationSlug");
        if (districtSlug.isBlank() || registrationSlug.isBlank()) {
            throw new IllegalArgumentException("District slug and registration slug are required for SP keypair.");
        }

        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(RSA_KEY_BITS, random);
            KeyPair pair = kpg.generateKeyPair();

            String commonName = buildCommonName(districtSlug, registrationSlug, spEntityId);
            byte[] certDer = buildSelfSignedX509Der(pair, commonName);

            // Round-trip verify with JDK CertificateFactory so malformed DER is impossible.
            X509Certificate cert = parseCertificateDer(certDer);
            cert.verify(pair.getPublic());

            String certPem = encodePem(PEM_CERT_HEADER, PEM_CERT_FOOTER, cert.getEncoded());
            String privateKeyPem = encodePem(PEM_KEY_HEADER, PEM_KEY_FOOTER, pair.getPrivate().getEncoded());
            byte[] ciphertext = sealPrivateKey(districtSlug.trim(), registrationSlug.trim(), privateKeyPem);
            String fingerprint = sha256FingerprintHex(cert.getEncoded());

            return new GeneratedSpKeypair(certPem, privateKeyPem, ciphertext, fingerprint);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to generate SAML SP RSA-2048 keypair", ex);
        }
    }

    /** Seals a PKCS#8 private key PEM with row-bound AES-256-GCM AAD. */
    public byte[] sealPrivateKey(String districtSlug, String registrationSlug, String privateKeyPem) {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(registrationSlug, "registrationSlug");
        if (privateKeyPem == null || privateKeyPem.isBlank()) {
            throw new IllegalArgumentException("SP private key PEM is required.");
        }
        return secrets.encrypt(
                privateKeyPem.getBytes(StandardCharsets.UTF_8),
                AuthSecrets.samlSpPrivateKeyContext(districtSlug.trim(), registrationSlug.trim()));
    }

    /** Unseals an AES-256-GCM sealed SP private key PEM using its district and registration slug AAD. */
    public String unsealPrivateKey(String districtSlug, String registrationSlug, byte[] ciphertext) {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(registrationSlug, "registrationSlug");
        if (ciphertext == null || ciphertext.length == 0) {
            throw new IllegalArgumentException("SP private key ciphertext is missing.");
        }
        byte[] raw = secrets.decrypt(
                ciphertext,
                AuthSecrets.samlSpPrivateKeyContext(districtSlug.trim(), registrationSlug.trim()));
        return new String(raw, StandardCharsets.UTF_8);
    }

    /**
     * Validates an X.509 certificate supplied either as PEM ({@code -----BEGIN CERTIFICATE-----}) or raw
     * Base64 DER (as embedded inside {@code <ds:X509Certificate>}) and returns canonical PEM.
     */
    public String normalizeAndValidateX509CertPem(String rawCertificate) {
        if (rawCertificate == null || rawCertificate.isBlank()) {
            throw new IllegalArgumentException("IdP X.509 signing certificate is required.");
        }
        String stripped = rawCertificate
                .replace(PEM_CERT_HEADER, "")
                .replace(PEM_CERT_FOOTER, "")
                .replaceAll("\\s+", "");
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException("IdP X.509 signing certificate is empty.");
        }
        byte[] der;
        try {
            der = Base64.getDecoder().decode(stripped);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("IdP X.509 signing certificate is not valid PEM/Base64.", ex);
        }
        try {
            X509Certificate cert = parseCertificateDer(der);
            return encodePem(PEM_CERT_HEADER, PEM_CERT_FOOTER, cert.getEncoded());
        } catch (CertificateEncodingException ex) {
            throw new IllegalArgumentException("IdP X.509 signing certificate could not be encoded.", ex);
        } catch (CertificateException ex) {
            throw new IllegalArgumentException("IdP X.509 signing certificate is not a valid X.509 certificate.", ex);
        }
    }

    /** Parses a PEM-encoded X.509 certificate into a JDK {@link X509Certificate}. */
    public static X509Certificate parseX509Certificate(String certPem) {
        if (certPem == null || certPem.isBlank()) {
            throw new IllegalArgumentException("X.509 certificate PEM is required.");
        }
        String stripped = certPem
                .replace(PEM_CERT_HEADER, "")
                .replace(PEM_CERT_FOOTER, "")
                .replaceAll("\\s+", "");
        try {
            byte[] der = Base64.getDecoder().decode(stripped);
            return parseCertificateDer(der);
        } catch (IllegalArgumentException | CertificateException ex) {
            throw new IllegalArgumentException("Invalid X.509 certificate PEM.", ex);
        }
    }

    /** Parses a PKCS#8 PEM-encoded RSA private key. */
    public static PrivateKey parsePrivateKeyPem(String privateKeyPem) {
        if (privateKeyPem == null || privateKeyPem.isBlank()) {
            throw new IllegalArgumentException("Private key PEM is required.");
        }
        String stripped = privateKeyPem
                .replace(PEM_KEY_HEADER, "")
                .replace(PEM_KEY_FOOTER, "")
                .replaceAll("\\s+", "");
        try {
            byte[] der = Base64.getDecoder().decode(stripped);
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (IllegalArgumentException | GeneralSecurityException ex) {
            throw new IllegalArgumentException("Invalid PKCS#8 RSA private key PEM.", ex);
        }
    }

    /** Computes the lowercase 64-character SHA-256 hex fingerprint of DER certificate bytes. */
    public static String sha256FingerprintHex(byte[] certDer) {
        Objects.requireNonNull(certDer, "certDer");
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return LOWER_HEX.formatHex(sha256.digest(certDer));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    // ---- Self-Signed RFC 5280 X.509v3 DER Builder ------------------------------------------------------

    private byte[] buildSelfSignedX509Der(KeyPair pair, String commonName) throws GeneralSecurityException {
        byte[] serialBytes = new byte[16];
        random.nextBytes(serialBytes);
        // Clear sign bit and set bit 6 so the 128-bit serial is strictly positive without a leading 0x00 pad.
        serialBytes[0] = (byte) ((serialBytes[0] & 0x7F) | 0x40);
        BigInteger serial = new BigInteger(1, serialBytes);

        Instant now = clock.instant();
        Instant notBefore = now.minus(CLOCK_SKEW_CUSHION);
        Instant notAfter = now.plus(CERT_VALIDITY);

        byte[] sigAlgId = derSequence(derOid(OID_SHA256_WITH_RSA), derNull());
        byte[] name = derSequence(
                derSet(derSequence(derOid(OID_COMMON_NAME), derUtf8String(commonName))),
                derSet(derSequence(derOid(OID_ORGANIZATION), derUtf8String("Hydrogen SIS"))));
        byte[] validity = derSequence(derTime(notBefore), derTime(notAfter));
        byte[] subjectPublicKeyInfo = pair.getPublic().getEncoded();

        // Extensions: BasicConstraints (CA=FALSE, critical) and KeyUsage (digitalSignature | keyEncipherment, critical)
        byte[] basicConstraintsExt = derSequence(
                derOid(OID_BASIC_CONSTRAINTS),
                derBoolean(true),
                derOctetString(derSequence()));
        byte[] keyUsageExt = derSequence(
                derOid(OID_KEY_USAGE),
                derBoolean(true),
                derOctetString(derBitString(new byte[] {(byte) 0xA0}, 5)));
        byte[] extensions = derExplicit(3, derSequence(basicConstraintsExt, keyUsageExt));

        byte[] tbsCertificate = derSequence(
                derExplicit(0, derInteger(BigInteger.TWO)), // X.509 v3
                derInteger(serial),
                sigAlgId,
                name,
                validity,
                name,
                subjectPublicKeyInfo,
                extensions);

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(pair.getPrivate(), random);
        signer.update(tbsCertificate);
        byte[] signatureBytes = signer.sign();

        return derSequence(tbsCertificate, sigAlgId, derBitString(signatureBytes, 0));
    }

    private static X509Certificate parseCertificateDer(byte[] der) throws CertificateException {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        return (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der));
    }

    private static String encodePem(String header, String footer, byte[] der) {
        return header + "\n" + PEM_ENCODER.encodeToString(der) + "\n" + footer + "\n";
    }

    private static String buildCommonName(String districtSlug, String registrationSlug, String spEntityId) {
        String candidate = "Hydrogen SIS SAML SP " + districtSlug.trim() + "/" + registrationSlug.trim();
        if (candidate.length() <= MAX_CN_LENGTH) {
            return candidate;
        }
        return candidate.substring(0, MAX_CN_LENGTH);
    }

    // ---- Minimal ASN.1 DER Primitives ------------------------------------------------------------------

    private static byte[] derSequence(byte[]... items) {
        return derTag(0x30, concat(items));
    }

    private static byte[] derSet(byte[]... items) {
        return derTag(0x31, concat(items));
    }

    private static byte[] derExplicit(int tagNumber, byte[] content) {
        return derTag(0xA0 | (tagNumber & 0x1F), content);
    }

    private static byte[] derInteger(BigInteger value) {
        return derTag(0x02, value.toByteArray());
    }

    private static byte[] derBitString(byte[] bytes, int unusedBits) {
        byte[] body = new byte[bytes.length + 1];
        body[0] = (byte) (unusedBits & 0x07);
        System.arraycopy(bytes, 0, body, 1, bytes.length);
        return derTag(0x03, body);
    }

    private static byte[] derOctetString(byte[] bytes) {
        return derTag(0x04, bytes);
    }

    private static byte[] derNull() {
        return new byte[] {0x05, 0x00};
    }

    private static byte[] derOid(byte[] encodedValue) {
        return derTag(0x06, encodedValue);
    }

    private static byte[] derUtf8String(String value) {
        return derTag(0x0C, value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] derBoolean(boolean value) {
        return new byte[] {0x01, 0x01, value ? (byte) 0xFF : 0x00};
    }

    private static byte[] derTime(Instant instant) {
        ZonedDateTime utc = instant.atZone(ZoneOffset.UTC);
        int year = utc.getYear();
        if (year >= 1950 && year <= 2049) {
            return derTag(0x17, UTC_TIME_FMT.format(utc).getBytes(StandardCharsets.US_ASCII));
        }
        return derTag(0x18, GEN_TIME_FMT.format(utc).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] derTag(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 8);
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else {
            int numBytes = 0;
            int tmp = len;
            while (tmp > 0) {
                numBytes++;
                tmp >>>= 8;
            }
            out.write(0x80 | numBytes);
            for (int shift = (numBytes - 1) * 8; shift >= 0; shift -= 8) {
                out.write((len >>> shift) & 0xFF);
            }
        }
        out.write(content, 0, content.length);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) {
            total += p.length;
        }
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }

    private static AuthSecrets resolveSecrets(ObjectProvider<AuthSecrets> provider, Environment environment) {
        AuthSecrets bean = provider != null ? provider.getIfAvailable() : null;
        if (bean != null) {
            return bean;
        }
        String prop = environment != null ? environment.getProperty("hydrogen.auth.secret-key") : null;
        if (prop != null && !prop.isBlank()) {
            return AuthSecrets.fromBase64(prop);
        }
        byte[] ephemeral = new byte[AuthSecrets.KEY_BYTES];
        new SecureRandom().nextBytes(ephemeral);
        return new AuthSecrets(ephemeral);
    }
}
