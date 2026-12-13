package org.hydrogen.dr.crypto;

import java.security.GeneralSecurityException;
import java.security.spec.AlgorithmParameterSpec;
import javax.crypto.KDF;
import javax.crypto.spec.HKDFParameterSpec;

/** HKDF-SHA256 (RFC 5869) via the JDK's own {@link KDF}; no third-party crypto. */
final class Hkdf {

    private Hkdf() {}

    static byte[] derive(byte[] ikm, byte[] salt, byte[] info, int length) {
        try {
            KDF kdf = KDF.getInstance("HKDF-SHA256");
            HKDFParameterSpec.Builder builder = HKDFParameterSpec.ofExtract().addIKM(ikm);
            if (salt != null && salt.length > 0) {
                builder = builder.addSalt(salt);
            }
            AlgorithmParameterSpec spec = builder.thenExpand(info, length);
            return kdf.deriveData(spec);
        } catch (GeneralSecurityException e) {
            throw new EnvelopeCryptoException("Key derivation failed", e);
        }
    }
}
