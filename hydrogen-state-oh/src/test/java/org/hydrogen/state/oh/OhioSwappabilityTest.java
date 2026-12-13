package org.hydrogen.state.oh;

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
import java.util.Map;
import java.util.ServiceLoader;
import java.util.TreeMap;
import org.hydrogen.spi.LoadedPlugins;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.PluginDescriptor;
import org.hydrogen.spi.PluginSecurityException;
import org.hydrogen.spi.PluginTrust;
import org.hydrogen.spi.SignedPluginLoader;
import org.hydrogen.spi.SpiVersion;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Proves the Ohio packs are a drop-in swap for Michigan: discovered by {@link ServiceLoader} with
 * {@code :hydrogen-state-mi} completely absent from the classpath, and loadable as a real, jarsigner-signed plugin JAR
 * through {@link SignedPluginLoader}. Coexistence WITH Michigan is proved separately by the {@code coexistenceTest}
 * suite, which keeps this suite's classpath free of Michigan.
 */
class OhioSwappabilityTest {

    private static final String SERVICES = "META-INF/services/org.hydrogen.spi.StateCompliancePack";
    private static final String STORE_PASSWORD = "changeit";

    @TempDir
    static Path shared;

    static Path moduleJar;

    @BeforeAll
    static void locateModuleJar() {
        String property = System.getProperty("hydrogen.ohio.jar");
        assertThat(property).as("system property hydrogen.ohio.jar (set by Gradle)").isNotBlank();
        moduleJar = Path.of(property);
        assertThat(moduleJar).as("the real hydrogen-state-oh JAR built by Gradle").isRegularFile();
    }

    // ---- ServiceLoader discovery with the Michigan module absent ------------------------------------------------

    @Test
    void serviceLoaderDiscoversExactlyOhio2025AndOhio2026() {
        Map<PackKey, StateCompliancePack> packs = new TreeMap<>(
                java.util.Comparator.comparing(PackKey::stateCode).thenComparingInt(PackKey::schoolYearStart));
        for (StateCompliancePack pack : ServiceLoader.load(StateCompliancePack.class)) {
            assertThat(packs.put(pack.key(), pack)).as("duplicate registration of " + pack.key()).isNull();
        }

        assertThat(packs).containsOnlyKeys(new PackKey("OH", 2025), new PackKey("OH", 2026));
        assertThat(packs.get(new PackKey("OH", 2025))).isInstanceOf(Ohio2025StateCompliancePack.class);
        assertThat(packs.get(new PackKey("OH", 2026))).isInstanceOf(Ohio2026StateCompliancePack.class);
        packs.values().forEach(pack -> {
            assertThat(pack.stateCode()).isEqualTo("OH");
            assertThat(pack.stateStudentIdLabel()).isEqualTo("SSID");
            assertThat(pack.spiVersion()).isEqualTo(SpiVersion.CURRENT);
            assertThat(pack.countDayAuditor()).isNotNull();
            assertThat(pack.graduationAuditor()).isNotNull();
            assertThat(pack.studentFieldValidator()).isNotNull();
        });
    }

    @Test
    void theMichiganModuleIsCompletelyAbsent() {
        assertThatThrownBy(() -> Class.forName("org.hydrogen.state.mi.MichiganStatePack"))
                .isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName("org.hydrogen.state.mi.StateCompliancePackRegistry"))
                .isInstanceOf(ClassNotFoundException.class);

        String classPath = System.getProperty("java.class.path");
        assertThat(classPath).doesNotContain("hydrogen-state-mi");
        assertThat(classPath).doesNotContain("spring-").doesNotContain("hibernate").doesNotContain("jackson-databind-2");
        for (StateCompliancePack pack : ServiceLoader.load(StateCompliancePack.class)) {
            assertThat(pack.stateCode()).as("only Ohio is registered").isEqualTo("OH");
        }
    }

    @Test
    void theTwoYearsCoexistAndBothRequireFinancialLiteracy() {
        // ORC 3313.603(C)(9)(a): every student who first entered ninth grade on or after July 1, 2022 owes 0.50 of
        // Financial Literacy. In SY 2025-26 that is every high-school student (class of 2026 onward), so the
        // ("OH", 2025) pack requires it exactly as the ("OH", 2026) pack does, inside the same 20.00 units.
        StateCompliancePack oh2025 = pack(2025);
        StateCompliancePack oh2026 = pack(2026);
        GraduationAuditInput empty = new GraduationAuditInput(List.of(), List.of(), List.of(), null);

        for (StateCompliancePack pack : List.of(oh2025, oh2026)) {
            GraduationAudit audit = pack.graduationAuditor().audit(empty);
            assertThat(audit.areas()).extracting(GraduationAudit.AreaProgress::area).contains("financial_literacy");
            assertThat(audit.totalRequired()).isEqualByComparingTo("20.00");
            assertThat(audit.areas().stream().filter(a -> a.area().equals("financial_literacy")).findFirst()
                    .orElseThrow().required()).isEqualByComparingTo("0.50");
            assertThat(audit.areas().stream().filter(a -> a.area().equals("elective")).findFirst()
                    .orElseThrow().required()).isEqualByComparingTo("4.50");
        }
        assertThat(oh2025.key()).isNotEqualTo(oh2026.key());
        assertThat(oh2025).isNotSameAs(oh2026);
    }

    private static StateCompliancePack pack(int year) {
        for (StateCompliancePack pack : ServiceLoader.load(StateCompliancePack.class)) {
            if (pack.schoolYearStart() == year) {
                return pack;
            }
        }
        throw new AssertionError("no pack for " + year);
    }

    // ---- The real module JAR, signed with keytool + jarsigner, loaded through SignedPluginLoader --------------------

    @Test
    void theRealSignedModuleJarLoadsThroughSignedPluginLoaderAndServesBothYears() throws Exception {
        Path keystore = keystore("oh-release", "Hydrogen Ohio Release Signing");
        Path signed = sign(moduleJar, keystore, "oh-release", "hydrogen-state-oh-signed.jar");
        PluginTrust trust = PluginTrust.builder().trustCertificate(certificate(keystore, "oh-release")).build();

        try (LoadedPlugins plugins = new SignedPluginLoader(trust, new HidesOhioParent(getClass().getClassLoader()))
                .load(signed)) {
            List<StateCompliancePack> packs = plugins.services(StateCompliancePack.class);

            assertThat(packs).extracting(StateCompliancePack::key)
                    .containsExactlyInAnyOrder(new PackKey("OH", 2025), new PackKey("OH", 2026));
            for (StateCompliancePack pack : packs) {
                assertThat(pack.stateStudentIdLabel()).isEqualTo("SSID");
                // really loaded from the signed jar by its own loader, not from the test classpath
                assertThat(pack.getClass().getClassLoader()).isNotSameAs(getClass().getClassLoader());
                assertThat(pack.getClass().getProtectionDomain().getCodeSource().getLocation().toString())
                        .endsWith("hydrogen-state-oh-signed.jar");
                assertThat(pack.getClass().getProtectionDomain().getCodeSource().getCodeSigners()).isNotNull().isNotEmpty();
            }
            // and the host-side classes are NOT the plugin's: the same names are separate Class objects
            assertThat(packs.getFirst().getClass()).isNotEqualTo(Ohio2025StateCompliancePack.class)
                    .isNotEqualTo(Ohio2026StateCompliancePack.class);

            assertThat(plugins.plugins()).singleElement().satisfies(p -> {
                assertThat(p.fileName()).isEqualTo("hydrogen-state-oh-signed.jar");
                assertThat(p.sha256()).matches("[0-9a-f]{64}");
                assertThat(p.signerCommonNames()).containsExactly("Hydrogen Ohio Release Signing");
                assertThat(p.trustedBy()).isEqualTo(PluginDescriptor.TrustBasis.TRUSTED_SIGNER);
                assertThat(p.manifest().implementationTitle()).isEqualTo("hydrogen-state-oh");
            });

            // the loaded pack does real work: an empty transcript needs 20.00 credits in both years
            StateCompliancePack loaded2026 = packs.stream().filter(p -> p.schoolYearStart() == 2026).findFirst().orElseThrow();
            GraduationAudit audit = loaded2026.graduationAuditor()
                    .audit(new GraduationAuditInput(List.of(), List.of(), List.of(), null));
            assertThat(audit.totalRequired()).isEqualByComparingTo("20.00");
            assertThat(loaded2026.studentFieldValidator().validate(Map.of("ssid", "AB1234567"))).isEmpty();
            assertThat(loaded2026.studentFieldValidator().validate(Map.of("ssid", "AB123"))).hasSize(1);
        }
    }

    @Test
    void theUnsignedModuleJarIsRefusedFailClosed() throws Exception {
        Path keystore = keystore("oh-trusted", "Hydrogen Ohio Release Signing");
        PluginTrust trust = PluginTrust.builder().trustCertificate(certificate(keystore, "oh-trusted")).build();
        Path unsigned = Files.copy(moduleJar, shared.resolve("hydrogen-state-oh-unsigned.jar"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        SignedPluginLoader loader = new SignedPluginLoader(trust, new HidesOhioParent(getClass().getClassLoader()));

        assertThatThrownBy(() -> loader.load(unsigned))
                .isInstanceOf(PluginSecurityException.class)
                .satisfies(e -> assertThat(((PluginSecurityException) e).reason())
                        .isEqualTo(PluginSecurityException.Reason.UNSIGNED));
    }

    @Test
    void theModuleJarSignedByAnUntrustedKeyIsRefused() throws Exception {
        Path trustedKs = keystore("oh-real", "Hydrogen Ohio Release Signing");
        Path rogueKs = keystore("oh-rogue", "Rogue Vendor");
        Path signedByRogue = sign(moduleJar, rogueKs, "oh-rogue", "hydrogen-state-oh-rogue.jar");
        PluginTrust trust = PluginTrust.builder().trustCertificate(certificate(trustedKs, "oh-real")).build();

        SignedPluginLoader loader = new SignedPluginLoader(trust, new HidesOhioParent(getClass().getClassLoader()));

        assertThatThrownBy(() -> loader.load(signedByRogue))
                .isInstanceOf(PluginSecurityException.class)
                .satisfies(e -> assertThat(((PluginSecurityException) e).reason())
                        .isEqualTo(PluginSecurityException.Reason.UNTRUSTED_SIGNER));
    }

    @Test
    void theModuleJarCarriesTheServicesFileAndNoClassPathManifestEntry() throws Exception {
        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(moduleJar.toFile())) {
            var services = jar.getEntry(SERVICES);
            assertThat(services).as("services entry in the real module jar").isNotNull();
            String text;
            try (InputStream in = jar.getInputStream(services)) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            assertThat(text.lines().map(String::strip).filter(l -> !l.isEmpty()))
                    .containsExactly("org.hydrogen.state.oh.Ohio2025StateCompliancePack",
                            "org.hydrogen.state.oh.Ohio2026StateCompliancePack");
            assertThat(jar.getManifest().getMainAttributes().getValue("Class-Path")).isNull();
            assertThat(jar.getManifest().getMainAttributes().getValue("Implementation-Title")).isEqualTo("hydrogen-state-oh");
        }
    }

    /**
     * The test classpath already contains the Ohio classes, and a URLClassLoader is parent-first, so without this the
     * "plugin" would silently resolve from the classpath. This parent shares the SPI (the same {@code Class} objects)
     * but hides every Ohio class and the services file, so everything Ohio can only come from the signed jar.
     */
    private static final class HidesOhioParent extends ClassLoader {

        HidesOhioParent(ClassLoader parent) {
            super("hides-ohio-parent", parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("org.hydrogen.state.oh.")) {
                throw new ClassNotFoundException(name + " is hidden from the plugin's parent");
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

    private static Path keystore(String alias, String commonName) throws IOException, InterruptedException {
        Path ks = shared.resolve(alias + ".p12");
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

    private static Path sign(Path jar, Path keystore, String alias, String signedName)
            throws IOException, InterruptedException {
        Path signed = shared.resolve(signedName);
        run(List.of(tool("jarsigner"), "-keystore", keystore.toString(), "-storepass", STORE_PASSWORD,
                "-signedjar", signed.toString(), jar.toString(), alias));
        assertThat(signed).as("jarsigner output").isRegularFile();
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
