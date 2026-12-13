package org.hydrogen.spi;

import java.util.List;

/**
 * What {@code District → System Info} shows for one component JAR (FERPA / SOC 2 audits, RESA support).
 *
 * @param fileName              the JAR file name
 * @param implementationTitle   manifest {@code Implementation-Title}, or {@code null}
 * @param implementationVersion manifest {@code Implementation-Version}, or {@code null}
 * @param gitCommit             manifest {@code Git-Commit}, or {@code null}
 * @param buildTimestamp        manifest {@code Build-Timestamp}, or {@code null}
 * @param sha256                lower-case hex SHA-256 of the JAR file
 * @param signature             verification outcome
 * @param signerCommonNames     CN of each signer's leaf certificate (empty unless {@link SignatureStatus#SIGNED_VALID})
 */
public record ComponentManifest(String fileName, String implementationTitle, String implementationVersion,
                                String gitCommit, String buildTimestamp, String sha256, SignatureStatus signature,
                                List<String> signerCommonNames) {

    public ComponentManifest {
        signerCommonNames = List.copyOf(signerCommonNames);
    }

    public enum SignatureStatus { UNSIGNED, SIGNED_VALID, SIGNATURE_INVALID }
}
