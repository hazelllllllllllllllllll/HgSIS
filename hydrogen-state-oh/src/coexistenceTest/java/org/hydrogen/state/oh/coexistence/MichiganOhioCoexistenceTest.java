package org.hydrogen.state.oh.coexistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.LocalDate;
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
import org.hydrogen.spi.StateCompliancePackRegistry;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.reporting.StateReportingPack;
import org.hydrogen.spi.reporting.StateReportingPack.CollectionExportResult;
import org.hydrogen.spi.reporting.StateReportingPack.CollectionSpec;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Michigan and Ohio on one host via the shared {@link StateCompliancePackRegistry}: all four keys resolve with no
 * collision, and {@code require} hands back the right pack for each state's graduation rules, funding/ADM auditor,
 * and statutory reporting pack ({@code MI} CEPI MSDS XML vs {@code OH} ODEW EMIS fixed-width {@code .seq}).
 * Proved twice: once on a shared classpath ({@code ServiceLoader}) and once with both real module JARs signed and
 * loaded through {@link SignedPluginLoader}.
 */
class MichiganOhioCoexistenceTest {

    private static final Set<PackKey> ALL_FOUR = Set.of(
            new PackKey("MI", 2025), new PackKey("MI", 2026), new PackKey("OH", 2025), new PackKey("OH", 2026));
    private static final String STORE_PASSWORD = "changeit";

    @TempDir
    Path dir;

    @Test
    void onOneClasspathAllFourKeysResolveWithNoCollision() {
        // The registry constructor throws on any duplicate key, so building it at all proves zero collisions.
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
        StateCompliancePack mi2026 = registry.require("MI", 2026);
        StateCompliancePack oh2026 = registry.require("OH", 2026);
        assertThat(mi2026.stateStudentIdLabel()).isEqualTo("UIC");
        assertThat(oh2026.stateStudentIdLabel()).isEqualTo("SSID");

        // Each state's own graduation rules answer: Ohio requires Financial Literacy, Michigan does not.
        GraduationAuditInput emptyGrad = new GraduationAuditInput(List.of(), List.of(), List.of(), null);
        GraduationAudit ohioGrad = registry.require("OH", 2025).graduationAuditor().audit(emptyGrad);
        GraduationAudit michiganGrad = registry.require("MI", 2025).graduationAuditor().audit(emptyGrad);
        assertThat(ohioGrad.areas()).extracting(GraduationAudit.AreaProgress::area).contains("financial_literacy");
        assertThat(michiganGrad.areas()).extracting(GraduationAudit.AreaProgress::area).doesNotContain("financial_literacy");

        // Ohio 2026 Count Day / ADM auditor rejects null with NullPointerException and executes real Ohio EMIS ADM/FTE
        // rules (calendar-day proration + split-enrollment FTE cap <= 1.0000, zero Michigan PAM 10/30-day deadlines).
        assertThatThrownBy(() -> oh2026.countDayAuditor().audit(null))
                .isInstanceOf(NullPointerException.class);

        LocalDate fundingDate = LocalDate.of(2026, 10, 7);
        CountDayInput ohioAdmInput = new CountDayInput(
                fundingDate,
                fundingDate,
                List.of(new CountDayInput.School(1L, "daily"), new CountDayInput.School(2L, "period")),
                List.of(),
                List.of(),
                List.of(
                        new CountDayInput.CalendarDay(null, LocalDate.of(2026, 10, 5), "instructional", null, null),
                        new CountDayInput.CalendarDay(null, LocalDate.of(2026, 10, 6), "instructional", null, null),
                        new CountDayInput.CalendarDay(null, LocalDate.of(2026, 10, 7), "count_day", null, null)),
                List.of(
                        new CountDayInput.Enrollment(101L, 1L, 1L, new BigDecimal("0.70"),
                                LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 7), "Maya", "Alpha"),
                        new CountDayInput.Enrollment(102L, 1L, 2L, new BigDecimal("0.50"),
                                LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 7), "Maya", "Alpha")),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                null);
        CountDayReport ohioAdm = oh2026.countDayAuditor().audit(ohioAdmInput);
        assertThat(ohioAdm.rows()).hasSize(2);
        assertThat(ohioAdm.summary().countableFte()).isEqualByComparingTo("1.0000");
        assertThat(ohioAdm.rows()).allSatisfy(row -> {
            assertThat(row.tenDayDeadline()).isNull();
            assertThat(row.thirtyDayDeadline()).isNull();
        });

        // Both MI and OH reporting packs coexist cleanly side-by-side without cross-contamination.
        StateReportingPack miReporting = mi2026.reportingPack().orElseThrow();
        StateReportingPack ohReporting = oh2026.reportingPack().orElseThrow();

        assertThat(miReporting.supportedCollections())
                .extracting(CollectionSpec::collectionCode)
                .containsExactly(
                        "mi_msds_fall_general",
                        "mi_msds_spring_general",
                        "mi_msds_srm",
                        "mi_msds_tsdl");
        assertThat(ohReporting.supportedCollections())
                .extracting(CollectionSpec::collectionCode)
                .containsExactly(
                        "oh_emis_fd",
                        "oh_emis_fn",
                        "oh_emis_fs",
                        "oh_emis_gi",
                        "oh_emis_gq",
                        "oh_emis_cn",
                        "oh_emis_ln",
                        "oh_emis_bundle");

        // Each state generates its own format and refuses the other state's collection codes fail-closed.
        DistrictSubmittingHeader ohHeader = new DistrictSubmittingHeader(
                "043802", "Columbus City Schools", "2026-2027", fundingDate, "District");
        StudentSubmissionRecord ohStudent = new StudentSubmissionRecord(
                10L, "SIS-10", "OH1234567", "Alvarez", "Sofia", "M",
                LocalDate.of(2012, 5, 10), "F", "09", "012345",
                LocalDate.of(2026, 8, 24), null, "01", null, "1",
                new BigDecimal("1.00"), "home", 180, 25, 0, 0,
                true, false, false, false, false);
        CollectionExportResult ohExport = ohReporting.generateCollection(
                "oh_emis_bundle", ohHeader, List.of(ohStudent), List.of());
        assertThat(ohExport.ok()).isTrue();
        assertThat(ohExport.mediaType()).isEqualTo("text/plain; charset=utf-8");
        assertThat(ohExport.fileName()).isEqualTo("emis-bundle-043802.seq");
        assertThat(new String(ohExport.content(), StandardCharsets.UTF_8)).contains("GI2027S043802OH1234567");

        DistrictSubmittingHeader miHeader = new DistrictSubmittingHeader(
                "81010", "Ann Arbor Public Schools", "2026-2027", fundingDate, "District");
        StudentSubmissionRecord miStudent = new StudentSubmissionRecord(
                20L, "SIS-20", "1234567890", "Baker", "Liam", null,
                LocalDate.of(2012, 3, 12), "M", "09", "01234",
                LocalDate.of(2026, 8, 24), null, "01", null, "01",
                new BigDecimal("1.00"), "home", 180, 25, 0, 0,
                true, false, false, false, false);
        CollectionExportResult miExport = miReporting.generateCollection(
                "mi_msds_fall_general", miHeader, List.of(miStudent), List.of());
        assertThat(miExport.ok()).isTrue();
        assertThat(miExport.mediaType()).isEqualTo("application/xml; charset=utf-8");
        assertThat(new String(miExport.content(), StandardCharsets.UTF_8)).contains("<FallGeneralCollectionGroup");

        assertThatThrownBy(() -> ohReporting.generateCollection("mi_msds_fall_general", ohHeader, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> miReporting.generateCollection("oh_emis_fd", miHeader, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);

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
