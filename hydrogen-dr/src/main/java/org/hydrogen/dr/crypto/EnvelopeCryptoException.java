package org.hydrogen.dr.crypto;

/**
 * Any envelope-crypto failure. Messages are deliberately generic and never contain key material,
 * plaintext, or ciphertext, so they are safe to log.
 */
public final class EnvelopeCryptoException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public EnvelopeCryptoException(String message) {
        super(message);
    }

    public EnvelopeCryptoException(String message, Throwable cause) {
        super(message, cause);
    }
}
