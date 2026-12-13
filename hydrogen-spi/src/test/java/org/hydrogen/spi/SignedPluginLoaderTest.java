package org.hydrogen.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.hydrogen.spi.PluginSecurityException.Reason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real signed JARs (JDK keytool + jarsigner) prove the loader is fail-closed BEFORE any plugin class is loaded.
 */
class SignedPluginLoaderTest {

    @TempDir
    static Path shared;

    static Path trustedKeystore;
    static Path untrustedKeystore;
    static Path expiredKeystore;
    static Path unsignedJar;
    static Path signedByTrusted;
    static Path signedByUntrusted;
    static Path signedByExpired;
    static Path signedByForgedChain;
    static Path signedByCaIssuedLeaf;
    static Path caCertificate;

    @BeforeAll
    static void buildFixtures() throws Exception {
        trustedKeystore = PluginFixtures.generateKeystore(shared, "trusted", "Hydrogen Release Signing", 0, 365);
        untrustedKeystore = PluginFixtures.generateKeystore(shared, "rogue", "Rogue Vendor", 0, 365);
        expiredKeystore = PluginFixtures.generateKeystore(shared, "expired", "Hydrogen Expired Signing", 30, 1);
        unsignedJar = PluginFixtures.buildUnsignedPluginJar(shared, "plugin-unsigned.jar");
        signedByTrusted = PluginFixtures.sign(unsignedJar, trustedKeystore, "trusted", "plugin-trusted.jar");
        signedByUntrusted = PluginFixtures.sign(unsignedJar, untrustedKeystore, "rogue", "plugin-rogue.jar");
        signedByExpired = PluginFixtures.sign(unsignedJar, expiredKeystore, "expired", "plugin-expired.jar");

        Path forgedKs = PluginFixtures.generateForgedChainKeystore(
                shared, PluginFixtures.certificate(trustedKeystore, "trusted"), "attacker");
        signedByForgedChain = PluginFixtures.sign(unsignedJar, forgedKs, "attacker", "plugin-forged-chain.jar");

        Path caLeafKs = PluginFixtures.generateCaIssuedKeystore(
                shared, "release-ca", "CN=Hydrogen Test Release CA, O=Hydrogen Test", "ca-leaf", "CA Issued Release Signing");
        signedByCaIssuedLeaf = PluginFixtures.sign(unsignedJar, caLeafKs, "ca-leaf", "plugin-ca-issued.jar");
        caCertificate = shared.resolve("release-ca.cer");
    }

    @BeforeEach
    @AfterEach
    void clearMarker() {
        System.clearProperty(PluginFixtures.LOADED_PROPERTY);
    }

    private static PluginTrust.Builder trustingReleaseKey() throws Exception {
        return PluginTrust.builder().trustCertificate(PluginFixtures.certificate(trustedKeystore, "trusted"));
    }

    private static PluginTrust.Builder trustingReleaseAndExpiredKeys() throws Exception {
        return trustingReleaseKey().trustCertificate(PluginFixtures.certificate(expiredKeystore, "expired"));
    }

    private static void assertRefused(PluginTrust trust, Path jar, Reason reason) {
        SignedPluginLoader loader = new SignedPluginLoader(trust);
        assertThatThrownBy(() -> loader.load(jar))
                .isInstanceOf(PluginSecurityException.class)
                .satisfies(e -> {
                    PluginSecurityException pse = (PluginSecurityException) e;
                    assertThat(pse.reason()).isEqualTo(reason);
                    assertThat(pse.jar().getFileName()).isEqualTo(jar.getFileName());
                    assertThat(pse.getMessage()).contains(jar.getFileName().toString());
                });
        assertThat(System.getProperty(PluginFixtures.LOADED_PROPERTY))
                .as("no plugin class may be initialised when the jar is refused").isNull();
    }

    @Test
    void validSignedJarWithTrustedCertLoadsAndInstantiatesViaServiceLoader() throws Exception {
        try (LoadedPlugins plugins = new SignedPluginLoader(trustingReleaseKey().build()).load(signedByTrusted)) {
            List<StateCompliancePack> packs = plugins.services(StateCompliancePack.class);

            assertThat(packs).hasSize(1);
            StateCompliancePack pack = packs.getFirst();
            assertThat(pack.stateCode()).isEqualTo("ZZ");
            assertThat(pack.schoolYearStart()).isEqualTo(2099);
            assertThat(pack.key()).isEqualTo(new PackKey("ZZ", 2099));
            assertThat(pack.spiVersion()).isEqualTo(SpiVersion.CURRENT);

            // The class really came from the plugin jar via its own loader, not from the test classpath.
            assertThat(pack.getClass().getClassLoader()).isNotSameAs(getClass().getClassLoader());
            assertThatThrownBy(() -> Class.forName(PluginFixtures.PLUGIN_CLASS, false, getClass().getClassLoader()))
                    .isInstanceOf(ClassNotFoundException.class);
            assertThat(System.getProperty(PluginFixtures.LOADED_PROPERTY)).isEqualTo("true");

            assertThat(plugins.plugins()).singleElement().satisfies(p -> {
                assertThat(p.fileName()).isEqualTo("plugin-trusted.jar");
                assertThat(p.sha256()).matches("[0-9a-f]{64}");
                assertThat(p.signerCommonNames()).containsExactly("Hydrogen Release Signing");
                assertThat(p.trustedBy()).isEqualTo(PluginDescriptor.TrustBasis.TRUSTED_SIGNER);
            });
        }
    }

    @Test
    void unsignedJarIsRefusedFailClosed() throws Exception {
        assertRefused(trustingReleaseKey().build(), unsignedJar, Reason.UNSIGNED);
    }

    @Test
    void tamperedEntryWithSignatureFilesIntactIsRefused() throws Exception {
        Path tampered = PluginFixtures.rewriteWithModifiedEntry(
                signedByTrusted, "testplugin/TestPack.class", "plugin-tampered-entry.jar");
        assertRefused(trustingReleaseKey().build(), tampered, Reason.TAMPERED);
    }

    @Test
    void oneByteFlippedInTheRawSignedJarIsRefused() throws Exception {
        Path flipped = PluginFixtures.flipRawByte(signedByTrusted, "testplugin/TestPack.class", "plugin-flipped.jar");
        assertRefused(trustingReleaseKey().build(), flipped, Reason.TAMPERED);
    }

    @Test
    void entryAppendedAfterSigningIsRefusedAsUnsigned() throws Exception {
        Path extended = PluginFixtures.rewriteWithExtraEntry(signedByTrusted, "evil/Backdoor.class", "plugin-extra.jar");
        assertRefused(trustingReleaseKey().build(), extended, Reason.UNSIGNED);
    }

    @Test
    void servicesFileAppendedAfterSigningIsRefused() throws Exception {
        Path extended = PluginFixtures.rewriteWithExtraEntry(
                signedByTrusted, "META-INF/services/org.hydrogen.spi.AiProvider", "plugin-extra-service.jar");
        assertRefused(trustingReleaseKey().build(), extended, Reason.UNSIGNED);
    }

    @Test
    void jarSignedByAnUntrustedKeyIsRefused() throws Exception {
        assertRefused(trustingReleaseKey().build(), signedByUntrusted, Reason.UNTRUSTED_SIGNER);
    }

    @Test
    void aLeafThatMerelyClaimsTheTrustedCertificateAsItsIssuerIsRefused() throws Exception {
        // The signature block carries [attacker leaf, real release cert]; names line up but the leaf was NOT signed by
        // the release key. Trust must be decided on the leaf and verified cryptographically, never on any chain member.
        assertRefused(trustingReleaseKey().build(), signedByForgedChain, Reason.UNTRUSTED_SIGNER);
    }

    @Test
    void aLeafCryptographicallyIssuedByATrustedCaIsAccepted() throws Exception {
        PluginTrust trust = PluginTrust.builder().trustCertificate(PluginFixtures.certificateFile(caCertificate)).build();
        try (LoadedPlugins plugins = new SignedPluginLoader(trust).load(signedByCaIssuedLeaf)) {
            assertThat(plugins.services(StateCompliancePack.class)).hasSize(1);
            assertThat(plugins.plugins().getFirst().signerCommonNames()).containsExactly("CA Issued Release Signing");
            assertThat(plugins.plugins().getFirst().trustedBy()).isEqualTo(PluginDescriptor.TrustBasis.TRUSTED_SIGNER);
        }
    }

    @Test
    void aLeafIssuedByACaThatIsNotTrustedIsRefused() throws Exception {
        assertRefused(trustingReleaseKey().build(), signedByCaIssuedLeaf, Reason.UNTRUSTED_SIGNER);
    }

    @Test
    void aCaIssuedLeafIsRefusedOnceItsIssuingCaCertificateExpiresAccordingToTheClock() throws Exception {
        PluginTrust trust = PluginTrust.builder().trustCertificate(PluginFixtures.certificateFile(caCertificate))
                .clock(Clock.offset(Clock.systemUTC(), Duration.ofDays(730))).build();
        assertRefused(trust, signedByCaIssuedLeaf, Reason.EXPIRED_CERTIFICATE);
    }

    @Test
    void trustStoreKeyStoreIsHonouredAsTrustAnchor() throws Exception {
        java.security.KeyStore trust = java.security.KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("release", PluginFixtures.certificate(trustedKeystore, "trusted"));
        PluginTrust fromStore = PluginTrust.builder().trustStore(trust).build();

        try (LoadedPlugins plugins = new SignedPluginLoader(fromStore).load(signedByTrusted)) {
            assertThat(plugins.services(StateCompliancePack.class)).hasSize(1);
        }
        clearMarker();
        assertRefused(fromStore, signedByUntrusted, Reason.UNTRUSTED_SIGNER);
    }

    @Test
    void expiredSigningCertificateIsRefusedEvenWhenTrusted() throws Exception {
        assertRefused(trustingReleaseAndExpiredKeys().build(), signedByExpired, Reason.EXPIRED_CERTIFICATE);
    }

    @Test
    void certificateThatExpiresLaterIsRefusedAccordingToTheInjectedClock() throws Exception {
        Clock inTwoYears = Clock.offset(Clock.systemUTC(), Duration.ofDays(730));
        assertRefused(trustingReleaseKey().clock(inTwoYears).build(), signedByTrusted, Reason.EXPIRED_CERTIFICATE);
    }

    @Test
    void sha256AllowlistAcceptsAnExactMatchForAnOtherwiseUntrustedSigner() throws Exception {
        String digest = ComponentManifestInspector.sha256Hex(signedByUntrusted);
        PluginTrust trust = PluginTrust.builder().allowSha256(digest.toUpperCase()).build();

        try (LoadedPlugins plugins = new SignedPluginLoader(trust).load(signedByUntrusted)) {
            assertThat(plugins.services(StateCompliancePack.class)).hasSize(1);
            assertThat(plugins.plugins().getFirst().trustedBy()).isEqualTo(PluginDescriptor.TrustBasis.SHA256_ALLOWLIST);
        }
    }

    @Test
    void sha256AllowlistRejectsAMismatch() throws Exception {
        String digest = ComponentManifestInspector.sha256Hex(signedByUntrusted);
        String wrong = (digest.charAt(0) == '0' ? "1" : "0") + digest.substring(1);
        assertRefused(PluginTrust.builder().allowSha256(wrong).build(), signedByUntrusted, Reason.UNTRUSTED_SIGNER);
    }

    @Test
    void sha256AllowlistNeverRescuesAnUnsignedJar() throws Exception {
        PluginTrust trust = PluginTrust.builder()
                .allowSha256(ComponentManifestInspector.sha256Hex(unsignedJar)).build();
        assertRefused(trust, unsignedJar, Reason.UNSIGNED);
    }

    @Test
    void sha256AllowlistNeverRescuesATamperedJar() throws Exception {
        Path tampered = PluginFixtures.rewriteWithModifiedEntry(
                signedByUntrusted, "testplugin/TestPack.class", "plugin-tampered-allowlisted.jar");
        PluginTrust trust = PluginTrust.builder().allowSha256(ComponentManifestInspector.sha256Hex(tampered)).build();
        assertRefused(trust, tampered, Reason.TAMPERED);
    }

    @Test
    void sha256AllowlistNeverRescuesAnExpiredSigner() throws Exception {
        PluginTrust trust = PluginTrust.builder()
                .allowSha256(ComponentManifestInspector.sha256Hex(signedByExpired)).build();
        assertRefused(trust, signedByExpired, Reason.EXPIRED_CERTIFICATE);
    }

    @Test
    void loadAllIsAllOrNothingAndIgnoresNonJarFiles(@TempDir Path pluginsDir) throws Exception {
        Files.copy(signedByTrusted, pluginsDir.resolve("good.jar"));
        Files.copy(unsignedJar, pluginsDir.resolve("bad.jar"));
        Files.writeString(pluginsDir.resolve("README.txt"), "not a plugin");
        SignedPluginLoader loader = new SignedPluginLoader(trustingReleaseKey().build());

        assertThatThrownBy(() -> loader.loadAll(pluginsDir))
                .isInstanceOf(PluginSecurityException.class)
                .hasMessageContaining("bad.jar");
        assertThat(System.getProperty(PluginFixtures.LOADED_PROPERTY)).isNull();

        Files.delete(pluginsDir.resolve("bad.jar"));
        try (LoadedPlugins plugins = loader.loadAll(pluginsDir)) {
            assertThat(plugins.plugins()).extracting(PluginDescriptor::fileName).containsExactly("good.jar");
            assertThat(plugins.services(StateCompliancePack.class)).hasSize(1);
        }
    }

    @Test
    void loadAllOnAMissingDirectoryYieldsNoPlugins(@TempDir Path base) throws Exception {
        try (LoadedPlugins plugins = new SignedPluginLoader(PluginTrust.builder().build()).loadAll(base.resolve("absent"))) {
            assertThat(plugins.plugins()).isEmpty();
            assertThat(plugins.services(StateCompliancePack.class)).isEmpty();
        }
    }

    @Test
    void theLoadedCopyIsVerifiedNotTheFileOnDisk(@TempDir Path pluginsDir) throws Exception {
        // Swapping the jar on disk after load() must not affect the already-verified, privately copied bytes.
        Path jar = Files.copy(signedByTrusted, pluginsDir.resolve("swap.jar"));
        try (LoadedPlugins plugins = new SignedPluginLoader(trustingReleaseKey().build()).load(jar)) {
            Files.copy(unsignedJar, jar, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            assertThat(plugins.services(StateCompliancePack.class)).hasSize(1);
        }
    }

    @Test
    void closeReleasesTheLoaderAndItsPrivateCopy() throws Exception {
        LoadedPlugins plugins = new SignedPluginLoader(trustingReleaseKey().build()).load(signedByTrusted);
        plugins.services(StateCompliancePack.class);
        plugins.close();
        plugins.close(); // idempotent
        assertThatThrownBy(() -> plugins.services(StateCompliancePack.class)).isInstanceOf(IllegalStateException.class);
    }
}
