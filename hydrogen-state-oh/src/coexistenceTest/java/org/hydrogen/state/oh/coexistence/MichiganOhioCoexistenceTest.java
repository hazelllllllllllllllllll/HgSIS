package org.hydrogen.state.oh.coexistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import org.hydrogen.spi.LoadedPlugins;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.PluginTrust;
import org.hydrogen.spi.SignedPluginLoader;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.state.mi.StateCompliancePackRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Michigan and Ohio on one host: all four keys resolve with no collision, and {@code require} hands back the right
 * pack for each. Proved twice, once with both modules on the classpath ({@code ServiceLoader}) and once with both real
 * module JARs signed and loaded through {@link SignedPluginLoader}.
 *
 * <p>The registry used here lives in the Michigan module; moving it out, selecting a pack per district, and feeding
 * {@link LoadedPlugins#services(Class)} into it in the host are recorded follow-ups.
 */
class MichiganOhioCoexistenceTest {

    private static final Set<PackKey> ALL_FOUR = Set.of(
            new PackKey("MI", 2025), new PackKey("MI", 2026), new PackKey("OH", 2025), new PackKey("OH", 2026));
    private static final String STORE_PASSWORD = "changeit";

    @TempDir
    Path dir;

    @Test
    void onOneClasspathAllFourKeysResolveWithNoCollision() {
        // the registry constructor throws on any duplicate key, so building it at all proves "no collision"
        StateCompliancePackRegistry registry = StateCompliancePackRegistry.fromServiceLoader();

        assertThat(registry.keys()).containsExactlyInAnyOrderElementsOf(ALL_FOUR);
        assertRequireReturnsTheRightPack(registry, "org.hydrogen.state.mi.Michigan", "org.hydrogen.state.oh.Ohio");
    }

    @Test
    void asTwoSignedPluginJarsAllFourKeysResolveWithNoCollision() throws Exception {
        Path keystore = keystore("hydrogen-release", "Hydrogen Release Signing");
        Path mi = sign(Path.of(property("hydrogen.michigan.jar")), keystore, "hydrogen-release", "hydrogen-state-mi-signed.jar");
        Path oh = sign(Path.of(property("hydrogen.ohio.jar")), keystore, "hydrogen-release", "hydrogen-state-oh-signed.jar");
        PluginTrust trust = PluginTrust.builder().trustCertificate(certificate(keystore, "hydrogen-release")).build();

        try (LoadedPlugins plugins = new SignedPluginLoader(trust, new HidesStatePacksParent(getClass().getClassLoader()))
                .load(mi, oh)) {
            List<StateCompliancePack> packs = plugins.services(StateCompliancePack.class);
            StateCompliancePackRegistry registry = new StateCompliancePackRegistry(packs);

            assertThat(registry.keys()).containsExactlyInAnyOrderElementsOf(ALL_FOUR);
            assertRequireReturnsTheRightPack(registry, "org.hydrogen.state.mi.Michigan", "org.hydrogen.state.oh.Ohio");
            for (StateCompliancePack pack : packs) {
                assertThat(pack.getClass().getClassLoader())
                        .as(pack.key() + " comes from a plugin loader, not the test classpath")
                        .isNotSameAs(getClass().getClassLoader());
                String jar = pack.getClass().getProtectionDomain().getCodeSource().getLocation().toString();
                assertThat(jar).endsWith(pack.stateCode().equals("MI") ? "hydrogen-state-mi-signed.jar"
                        : "hydrogen-state-oh-signed.jar");
            }
            assertThat(plugins.plugins()).hasSize(2);
        }
    }

    private static void assertRequireReturnsTheRightPack(StateCompliancePackRegistry registry, String miPrefix,
                                                         String ohPrefix) {
        for (PackKey key : ALL_FOUR) {
            StateCompliancePack pack = registry.require(key.stateCode(), key.schoolYearStart());
            assertThat(pack.key()).isEqualTo(key);
            assertThat(pack.getClass().getName())
                    .startsWith(key.stateCode().equals("MI") ? miPrefix : ohPrefix)
                    .contains(Integer.toString(key.schoolYearStart()));
        }
        assertThat(registry.require("MI", 2026).stateStudentIdLabel()).isEqualTo("UIC");
        assertThat(registry.require("OH", 2026).stateStudentIdLabel()).isEqualTo("SSID");

        // each state's own rules answer: Ohio requires Financial Literacy, Michigan's audit does not have that area
        GraduationAuditInput empty = new GraduationAuditInput(List.of(), List.of(), List.of(), null);
        GraduationAudit ohio = registry.require("OH", 2025).graduationAuditor().audit(empty);
        GraduationAudit michigan = registry.require("MI", 2025).graduationAuditor().audit(empty);
        assertThat(ohio.areas()).extracting(GraduationAudit.AreaProgress::area).contains("financial_literacy");
        assertThat(michigan.areas()).extracting(GraduationAudit.AreaProgress::area).doesNotContain("financial_literacy");

        // and Ohio never answers a Count Day question with Michigan's rules
        assertThatThrownBy(() -> registry.require("OH", 2026).countDayAuditor().audit(null))
                .isInstanceOf(UnsupportedOperationException.class);

        assertThatThrownBy(() -> registry.require("IN", 2026)).isInstanceOf(NoSuchElementException.class);
    }

    private static String property(String name) {
        String value = System.getProperty(name);
        assertThat(value).as("system property " + name + " (set by Gradle)").isNotBlank();
        return value;
    }

    /** Shares the SPI with the plugins but hides both state modules and their services files. */
    private static final class HidesStatePacksParent extends ClassLoader {

        HidesStatePacksParent(ClassLoader parent) {
            super("hides-state-packs-parent", parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("org.hydrogen.state.oh.") || name.startsWith("org.hydrogen.state.mi.")) {
                throw new ClassNotFoundException(name + " is hidden from the plugins' parent");
            }
            return super.loadClass(name, resolve);
        }

        @Override
        public URL getResource(String name) {
            return name.startsWith("META-INF/services/") ? null : super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            return name.startsWith("META-INF/services/") ? Collections.emptyEnumeration() : super.getResources(name);
        }
    }

    // ---- keytool / jarsigner helpers ------------------------------------------------------------------------------

    private Path keystore(String alias, String commonName) throws IOException, InterruptedException {
        Path ks = dir.resolve(alias + ".p12");
        run(List.of(tool("keytool"), "-genkeypair", "-alias", alias, "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=" + commonName + ", O=Hydrogen Test", "-validity", "365",
                "-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", STORE_PASSWORD));
        return ks;
    }

    private static X509Certificate certificate(Path keystore, String alias) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            store.load(in, STORE_PASSWORD.toCharArray());
        }
        return (X509Certificate) store.getCertificate(alias);
    }

    private Path sign(Path jar, Path keystore, String alias, String signedName) throws IOException, InterruptedException {
        assertThat(jar).as("module jar built by Gradle").isRegularFile();
        Path signed = dir.resolve(signedName);
        run(List.of(tool("jarsigner"), "-keystore", keystore.toString(), "-storepass", STORE_PASSWORD,
                "-signedjar", signed.toString(), jar.toString(), alias));
        return signed;
    }

    private static String tool(String name) {
        String exe = System.getProperty("os.name").toLowerCase().contains("win") ? name + ".exe" : name;
        return Path.of(System.getProperty("java.home"), "bin", exe).toString();
    }

    private static void run(List<String> command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        p.getInputStream().transferTo(log);
        if (p.waitFor() != 0) {
            throw new IllegalStateException("command failed: " + command + "\n" + log.toString(StandardCharsets.UTF_8));
        }
    }
}
