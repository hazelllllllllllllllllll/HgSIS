package org.hydrogen.domain.auth;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The one server secret behind sign-in, and what is derived from it: AES-256-GCM for secrets Hydrogen must read
 * back (TOTP seeds, OIDC client secrets, SAML SP private keys), and HMAC-SHA-256 keyed hashes for codes it only
 * has to recognise (email codes, recovery codes).
 *
 * <p>The master key is 32 random bytes, configured as {@code hydrogen.auth.secret-key} in base64. It is never used
 * directly: the cipher key and each hash key are HMACs of it with a fixed label, so a hash can never be mistaken for
 * a ciphertext key.
 *
 * <p>Ciphertext is {@code 0x01 || 12-byte IV || ciphertext || 16-byte tag}. Each value is encrypted with a
 * <em>context</em> as GCM additional data, naming the district and the row it belongs to (see
 * {@link #totpSecretContext}, {@link #oidcClientSecretContext}, and {@link #samlSpPrivateKeyContext}). A ciphertext
 * copied to another user, client, provider or district then fails to decrypt instead of quietly working there.
 */
public final class AuthSecrets {

    public static final int KEY_BYTES = 32;
    private static final byte VERSION = 1;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec cipherKey;
    private final byte[] master;
    private final SecureRandom random = new SecureRandom();

    public AuthSecrets(byte[] masterKey) {
        Objects.requireNonNull(masterKey, "masterKey");
        if (masterKey.length != KEY_BYTES) {
            throw new IllegalArgumentException("hydrogen.auth.secret-key must be " + KEY_BYTES + " bytes, base64-encoded");
        }
        this.master = masterKey.clone();
        this.cipherKey = new SecretKeySpec(hmac(master, "hydrogen.auth.aes-gcm.v1".getBytes(StandardCharsets.UTF_8)), "AES");
    }

    /** @throws IllegalArgumentException if the text is missing, not base64, or not 32 bytes */
    public static AuthSecrets fromBase64(String base64) {
        if (base64 == null || base64.isBlank()) {
            throw new IllegalArgumentException("hydrogen.auth.secret-key is required: 32 random bytes, base64-encoded "
                    + "(for example the output of: openssl rand -base64 32)");
        }
        byte[] key;
        try {
            key = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("hydrogen.auth.secret-key is not valid base64", e);
        }
        return new AuthSecrets(key);
    }

    /** The context a user's TOTP seed is encrypted under. */
    public static String totpSecretContext(String districtSlug, long userId) {
        return "totp_credentials|" + districtSlug + "|" + userId;
    }

    /** The context an OIDC client secret in {@code district_oidc_configs} is encrypted under. */
    public static String oidcClientSecretContext(String districtSlug, String issuerUri, String clientId) {
        return "district_oidc_configs|" + districtSlug + "|" + issuerUri + "|" + clientId;
    }

    /** The context a SAML 2.0 SP private key in {@code saml_identity_providers} is encrypted under. */
    public static String samlSpPrivateKeyContext(String districtSlug, String registrationSlug) {
        return "saml_identity_providers|" + districtSlug + "|" + registrationSlug;
    }

    public byte[] encrypt(byte[] plaintext, String context) {
        Objects.requireNonNull(plaintext, "plaintext");
        Objects.requireNonNull(context, "context");
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, cipherKey, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(plaintext);
            return ByteBuffer.allocate(1 + IV_BYTES + sealed.length).put(VERSION).put(iv).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM encryption failed", e);
        }
    }

    /** @throws IllegalArgumentException if the bytes were not made by this key under this context, or were altered */
    public byte[] decrypt(byte[] ciphertext, String context) {
        Objects.requireNonNull(ciphertext, "ciphertext");
        Objects.requireNonNull(context, "context");
        if (ciphertext.length < 1 + IV_BYTES + TAG_BITS / 8 || ciphertext[0] != VERSION) {
            throw new IllegalArgumentException("Not a Hydrogen ciphertext");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, cipherKey,
                    new GCMParameterSpec(TAG_BITS, Arrays.copyOfRange(ciphertext, 1, 1 + IV_BYTES)));
            cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(ciphertext, 1 + IV_BYTES, ciphertext.length - 1 - IV_BYTES);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new IllegalArgumentException("Ciphertext does not match its key or context", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM decryption failed", e);
        }
    }

    /** HMAC-SHA-256 of {@code value} under a key reserved for {@code purpose}; 32 bytes. */
    public byte[] keyedHash(String purpose, String value) {
        byte[] purposeKey = hmac(master, ("hydrogen.auth.hash.v1|" + purpose).getBytes(StandardCharsets.UTF_8));
        return hmac(purposeKey, value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }
}
