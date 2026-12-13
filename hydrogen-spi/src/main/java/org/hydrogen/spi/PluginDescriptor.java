package org.hydrogen.spi;

import java.nio.file.Path;
import java.util.List;

/**
 * A plugin JAR that passed verification.
 *
 * @param source             the JAR as the operator placed it
 * @param fileName           its file name
 * @param sha256             SHA-256 of the exact bytes that were verified and are loaded
 * @param signerCommonNames  CN of each signer's leaf certificate
 * @param trustedBy          why the JAR was trusted
 * @param manifest           manifest metadata for {@code District → System Info}
 */
public record PluginDescriptor(Path source, String fileName, String sha256, List<String> signerCommonNames,
                               TrustBasis trustedBy, ComponentManifest manifest) {

    public PluginDescriptor {
        signerCommonNames = List.copyOf(signerCommonNames);
    }

    public enum TrustBasis { TRUSTED_SIGNER, SHA256_ALLOWLIST }
}
