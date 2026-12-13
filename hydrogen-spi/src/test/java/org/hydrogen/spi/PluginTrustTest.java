package org.hydrogen.spi;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Trust is decided on the LEAF signer certificate and verified cryptographically. The certificate chain inside a JAR
 * signature block is attacker-supplied and the JDK links it by issuer/subject NAME only, so a chain member that happens
 * to equal a trusted certificate proves nothing.
 */
class PluginTrustTest {

    @TempDir
    static Path shared;

    static X509Certificate releaseCert;
    static X509Certificate forgedLeaf;
    static X509Certificate caCert;
    static X509Certificate caIssuedLeaf;
    static X509Certificate unrelatedLeaf;

    @BeforeAll
    static void fixtures() throws Exception {
        Path release = PluginFixtures.generateKeystore(shared, "release", "Hydrogen Release Signing", 0, 365);
        releaseCert = PluginFixtures.certificate(release, "release");

        Path forged = PluginFixtures.generateForgedChainKeystore(shared, releaseCert, "attacker");
        forgedLeaf = (X509Certificate) chainOf(forged, "attacker").get(0);

        Path caLeaf = PluginFixtures.generateCaIssuedKeystore(
                shared, "pki-ca", "CN=Hydrogen Test PKI CA, O=Hydrogen Test", "pki-leaf", "PKI Leaf");
        List<Certificate> pki = chainOf(caLeaf, "pki-leaf");
        caIssuedLeaf = (X509Certificate) pki.get(0);
        caCert = PluginFixtures.certificateFile(shared.resolve("pki-ca.cer"));

        unrelatedLeaf = PluginFixtures.certificate(
                PluginFixtures.generateKeystore(shared, "other", "Someone Else", 0, 365), "other");
    }

    private static List<Certificate> chainOf(Path keystore, String alias) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(keystore)) {
            store.load(in, PluginFixtures.STORE_PASSWORD.toCharArray());
        }
        return List.of(store.getCertificateChain(alias));
    }

    @Test
    void aForgedLeafThatClaimsTheTrustedIssuerIsNotTrustedEvenWhenTheRealCertificateRidesAlongInTheChain() {
        PluginTrust trust = PluginTrust.builder().trustCertificate(releaseCert).build();

        assertThat(forgedLeaf.getIssuerX500Principal()).isEqualTo(releaseCert.getSubjectX500Principal());
        assertThat(trust.trusts(List.of(forgedLeaf, releaseCert))).isFalse();
        assertThat(trust.trusts(List.of(forgedLeaf))).isFalse();
    }

    @Test
    void aChainMemberMatchingAnAnchorDoesNotMakeAnUnrelatedLeafTrusted() {
        PluginTrust trust = PluginTrust.builder().trustCertificate(releaseCert).build();
        assertThat(trust.trusts(List.of(unrelatedLeaf, releaseCert))).isFalse();
    }

    @Test
    void theLeafItselfBeingAnAnchorIsTrusted() {
        assertThat(PluginTrust.builder().trustCertificate(releaseCert).build().trusts(List.of(releaseCert))).isTrue();
    }

    @Test
    void aLeafIssuedByATrustedCaIsTrustedWithOrWithoutTheCaInTheChain() {
        PluginTrust trust = PluginTrust.builder().trustCertificate(caCert).build();
        assertThat(trust.trusts(List.of(caIssuedLeaf, caCert))).isTrue();
        assertThat(trust.trusts(List.of(caIssuedLeaf))).isTrue();
    }

    @Test
    void aLeafIssuedByAnUntrustedCaIsNotTrusted() {
        assertThat(PluginTrust.builder().trustCertificate(releaseCert).build().trusts(List.of(caIssuedLeaf, caCert))).isFalse();
    }

    @Test
    void pathValidationUsesTheInjectedClock() {
        PluginTrust later = PluginTrust.builder().trustCertificate(caCert)
                .clock(Clock.offset(Clock.systemUTC(), Duration.ofDays(730))).build();
        assertThat(later.trusts(List.of(caIssuedLeaf, caCert))).isFalse();
    }

    @Test
    void anEmptyChainOrNoAnchorsTrustsNothing() {
        assertThat(PluginTrust.builder().trustCertificate(releaseCert).build().trusts(List.of())).isFalse();
        assertThat(PluginTrust.builder().build().trusts(List.of(releaseCert))).isFalse();
    }
}
