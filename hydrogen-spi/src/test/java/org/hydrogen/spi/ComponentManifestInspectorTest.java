package org.hydrogen.spi;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Powers District → System Info: manifest metadata + SHA-256 + signer CN for each loaded component. */
class ComponentManifestInspectorTest {

    @TempDir
    static Path shared;

    static Path unsigned;
    static Path signed;
    static Path tampered;

    @BeforeAll
    static void fixtures() throws Exception {
        Path ks = PluginFixtures.generateKeystore(shared, "inspector", "Hydrogen, Inc. Release", 0, 365);
        unsigned = PluginFixtures.buildUnsignedPluginJar(shared, "inspect-unsigned.jar");
        signed = PluginFixtures.sign(unsigned, ks, "inspector", "inspect-signed.jar");
        tampered = PluginFixtures.rewriteWithModifiedEntry(signed, "testplugin/TestPack.class", "inspect-tampered.jar");
    }

    @Test
    void reportsManifestAttributesDigestAndSignerForASignedJar() throws Exception {
        ComponentManifest m = ComponentManifestInspector.inspect(signed);

        assertThat(m.fileName()).isEqualTo("inspect-signed.jar");
        assertThat(m.implementationTitle()).isEqualTo("hydrogen-state-zz");
        assertThat(m.implementationVersion()).isEqualTo("2099.1.0");
        assertThat(m.gitCommit()).isEqualTo("deadbeef1234");
        assertThat(m.buildTimestamp()).isEqualTo("2026-12-13T00:00:00Z");
        assertThat(m.signature()).isEqualTo(ComponentManifest.SignatureStatus.SIGNED_VALID);
        // RFC 2253 escaping of the comma inside the CN must round-trip.
        assertThat(m.signerCommonNames()).containsExactly("Hydrogen, Inc. Release");
        assertThat(m.sha256()).isEqualTo(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(signed))));
    }

    @Test
    void reportsAnUnsignedJarAsUnsignedWithNoSigner() throws Exception {
        ComponentManifest m = ComponentManifestInspector.inspect(unsigned);
        assertThat(m.signature()).isEqualTo(ComponentManifest.SignatureStatus.UNSIGNED);
        assertThat(m.signerCommonNames()).isEmpty();
        assertThat(m.implementationTitle()).isEqualTo("hydrogen-state-zz");
    }

    @Test
    void reportsATamperedJarAsInvalidInsteadOfThrowing() throws Exception {
        ComponentManifest m = ComponentManifestInspector.inspect(tampered);
        assertThat(m.signature()).isEqualTo(ComponentManifest.SignatureStatus.SIGNATURE_INVALID);
    }

    @Test
    void inspectsTheJarAClassWasLoadedFromAndAbstainsForDirectories() {
        // Test classes run from a directory, not a jar: nothing to inspect, and that is not an error.
        assertThat(ComponentManifestInspector.inspectCodeSourceOf(ComponentManifestInspectorTest.class)).isEmpty();
        // JDK classes have no code source we can inspect either.
        Optional<ComponentManifest> jdk = ComponentManifestInspector.inspectCodeSourceOf(String.class);
        assertThat(jdk).isEmpty();
    }
}
