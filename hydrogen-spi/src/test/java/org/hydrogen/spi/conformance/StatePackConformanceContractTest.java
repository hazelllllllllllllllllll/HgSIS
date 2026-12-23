package org.hydrogen.spi.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.GraduationAuditor;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.PluginTrust;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StudentFieldValidator;
import org.hydrogen.spi.StudentFieldValidator.FieldViolation;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.spi.conformance.StatePackBytecodeGuard.GuardReport;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.spi.reporting.StateReportingPack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Self-tests for {@link StatePackConformanceContract} and {@link StatePackBytecodeGuard}:
 * <ul>
 *   <li>A compliant pure-JDK dummy pack passes both the conformance contract and bytecode guard;</li>
 *   <li>A real compiled and signed plugin JAR loads through {@code SignedPluginLoader} and passes full
 *       conformance while an unsigned archive is refused fail-closed;</li>
 *   <li>Non-compliant packs using {@code double}/{@code float} or forbidden dependencies
 *       ({@code org.springframework}, {@code java.sql}, {@code java.net}, {@code java.nio.file},
 *       {@code ProcessBuilder}, {@code com.fasterxml}) fail closed;</li>
 *   <li>Broken contract implementations (PII echo, null auditor, empty reporting collections) fail closed.</li>
 * </ul>
 */
class StatePackConformanceContractTest {

    private static final String STORE_PASSWORD = "changeit";

    @TempDir
    Path tempDir;

    @Test
    void compliantDummyPackPassesContractAndBytecodeGuard() throws Exception {
        CompliantDummyPack pack = new CompliantDummyPack();

        StatePackConformanceContract.verifyPack(pack);
        StatePackConformanceContract.verifyAttendanceThresholds(
                new BigDecimal("30.00"),
                hours -> {
                    if (hours.signum() < 0) {
                        throw new IllegalArgumentException("Hours must not be negative");
                    }
                    return hours.compareTo(new BigDecimal("30.00")) >= 0;
                });

        StatePackBytecodeGuard.assertClassCompliant(CompliantDummyPack.class);
        GuardReport report = StatePackBytecodeGuard.inspectClass(CompliantDummyPack.class);
        assertThat(report.isCompliant()).isTrue();
        assertThat(report.classesScanned()).isEqualTo(1);
        assertThat(report.methodsScanned()).isGreaterThan(5);
    }

    @Test
    void compliantSignedPluginJarPassesFullConformanceAndRejectsUnsigned() throws Exception {
        Path unsignedJar = buildCompliantPluginJar(tempDir, "dummy-xx-unsigned.jar");
        Path keystore = generateKeystore(tempDir, "conformance-release", "Hydrogen Conformance Test");
        Path signedJar = signJar(unsignedJar, keystore, "conformance-release", "dummy-xx-signed.jar");
        PluginTrust trust = PluginTrust.builder()
                .trustCertificate(loadCertificate(keystore, "conformance-release"))
                .build();

        StatePackConformanceContract.verifySignedPluginJar(
                signedJar,
                unsignedJar,
                trust,
                Set.of(new PackKey("XX", 2026)),
                StatePackConformanceContractTest.class.getClassLoader());
    }

    @Test
    void bytecodeGuardFailsClosedOnFloatingPointUsage() throws Exception {
        GuardReport doubleMath = StatePackBytecodeGuard.inspectClass(DoubleMathOffender.class);
        assertThat(doubleMath.isCompliant()).isFalse();
        assertThat(doubleMath.floatingPointViolations()).anyMatch(v -> v.contains("DMUL"));
        assertThatThrownBy(() -> StatePackBytecodeGuard.assertClassCompliant(DoubleMathOffender.class))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("[FLOAT/DOUBLE]");

        GuardReport bigDecimalFromDouble = StatePackBytecodeGuard.inspectClass(BigDecimalDoubleOffender.class);
        assertThat(bigDecimalFromDouble.isCompliant()).isFalse();
        assertThat(bigDecimalFromDouble.floatingPointViolations()).anyMatch(v -> v.contains("valueOf(D)"));

        GuardReport floatFieldAndArray = StatePackBytecodeGuard.inspectClass(FloatArrayOffender.class);
        assertThat(floatFieldAndArray.isCompliant()).isFalse();
        assertThat(floatFieldAndArray.floatingPointViolations())
                .anyMatch(v -> v.contains("field cachedWeight"))
                .anyMatch(v -> v.contains("NEWARRAY float"));
    }

    @Test
    void bytecodeGuardFailsClosedOnForbiddenJdkAndFrameworkDependencies() throws Exception {
        for (Class<?> offender : List.of(
                SqlOffender.class,
                NetOffender.class,
                FileOffender.class,
                ProcessOffender.class)) {
            GuardReport report = StatePackBytecodeGuard.inspectClass(offender);
            assertThat(report.isCompliant())
                    .as(offender.getSimpleName() + " must fail bytecode guard")
                    .isFalse();
            assertThat(report.forbiddenDependencyViolations()).isNotEmpty();
            assertThatThrownBy(() -> StatePackBytecodeGuard.assertClassCompliant(offender))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("[FORBIDDEN-DEP]");
        }

        // Compile real bytecode referencing org.springframework and com.fasterxml in tempDir without
        // adding those dependencies to hydrogen-spi's classpath.
        Path stubSrc = Files.createDirectories(tempDir.resolve("forbidden-stubs-src"));
        Path stubClasses = Files.createDirectories(tempDir.resolve("forbidden-stubs-classes"));
        Path springStub = writeSource(stubSrc, "org/springframework/context/ApplicationContext.java", """
                package org.springframework.context;
                public interface ApplicationContext {}
                """);
        Path jacksonStub = writeSource(stubSrc, "com/fasterxml/jackson/databind/ObjectMapper.java", """
                package com.fasterxml.jackson.databind;
                public final class ObjectMapper {}
                """);

        Path offenderSrc = Files.createDirectories(tempDir.resolve("forbidden-offender-src"));
        Path offenderClasses = Files.createDirectories(tempDir.resolve("forbidden-offender-classes"));
        Path springUser = writeSource(offenderSrc, "badpack/SpringPackOffender.java", """
                package badpack;
                import org.springframework.context.ApplicationContext;
                public final class SpringPackOffender {
                    ApplicationContext ctx;
                }
                """);
        Path jacksonUser = writeSource(offenderSrc, "badpack/JacksonPackOffender.java", """
                package badpack;
                import com.fasterxml.jackson.databind.ObjectMapper;
                public final class JacksonPackOffender {
                    public ObjectMapper mapper() { return new ObjectMapper(); }
                }
                """);

        compile(stubClasses, "", List.of(springStub, jacksonStub));
        compile(offenderClasses, stubClasses.toString(), List.of(springUser, jacksonUser));

        GuardReport dirReport = StatePackBytecodeGuard.inspectDirectory(offenderClasses);
        assertThat(dirReport.classesScanned()).isEqualTo(2);
        assertThat(dirReport.isCompliant()).isFalse();
        assertThat(dirReport.forbiddenDependencyViolations())
                .anyMatch(v -> v.contains("org.springframework.context.ApplicationContext"))
                .anyMatch(v -> v.contains("com.fasterxml.jackson.databind.ObjectMapper"));
        assertThatThrownBy(() -> StatePackBytecodeGuard.assertDirectoryCompliant(offenderClasses))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("[FORBIDDEN-DEP]");
    }

    @Test
    void conformanceContractFailsClosedOnBrokenPacks() {
        StateCompliancePack piiLeakingPack = new CompliantDummyPack() {
            @Override
            public StudentFieldValidator studentFieldValidator() {
                return fields -> fields.containsKey("state_student_id")
                        ? List.of(new FieldViolation("state_student_id", "bad", "Invalid value: " + fields.get("state_student_id")))
                        : List.of();
            }
        };
        assertThatThrownBy(() -> StatePackConformanceContract.verifyPack(piiLeakingPack))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("never echo raw student PII");

        StateCompliancePack emptyReportingPack = new CompliantDummyPack() {
            @Override
            public Optional<StateReportingPack> reportingPack() {
                return Optional.of(new StateReportingPack() {
                    @Override public List<CollectionSpec> supportedCollections() { return List.of(); }
                    @Override public List<CountDayEligibilityResult> evaluateCountDay(DistrictSubmittingHeader h, List<StudentSubmissionRecord> s) { return List.of(); }
                    @Override public CollectionExportResult generateCollection(String c, DistrictSubmittingHeader h, List<StudentSubmissionRecord> s, List<CourseLinkRecord> l) {
                        return new CollectionExportResult(c, "empty.txt", "text/plain", new byte[0], 0, List.of());
                    }
                });
            }
        };
        assertThatThrownBy(() -> StatePackConformanceContract.verifyPack(emptyReportingPack))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("supportedCollections()");
    }

    // ---- Compliant dummy pack (pure JDK + BigDecimal) --------------------------------------------------

    static class CompliantDummyPack implements StateCompliancePack {

        @Override public String stateCode() { return "XX"; }
        @Override public int schoolYearStart() { return 2026; }
        @Override public String stateStudentIdLabel() { return "XX-SID"; }

        @Override
        public CountDayAuditor countDayAuditor() {
            return input -> {
                if (input == null) {
                    throw new NullPointerException("input");
                }
                CountDayReport.Summary summary = new CountDayReport.Summary(
                        0, 0, 0, 0, 0, 0, 0, new BigDecimal("0.0000"), new BigDecimal("0.0000"));
                return new CountDayReport(input.countDay(), summary, List.of());
            };
        }

        @Override
        public GraduationAuditor graduationAuditor() {
            return input -> {
                if (input == null) {
                    throw new NullPointerException("input");
                }
                for (TranscriptEntry entry : input.entries()) {
                    if (entry.creditsEarned() != null && entry.creditsEarned().signum() < 0) {
                        throw new IllegalArgumentException("Negative credit on entry " + entry.id());
                    }
                }
                return new GraduationAudit(
                        "on_track",
                        new BigDecimal("0.00"),
                        new BigDecimal("20.00"),
                        List.of(),
                        List.of(),
                        List.of());
            };
        }

        @Override
        public StudentFieldValidator studentFieldValidator() {
            return fields -> {
                if (fields == null || fields.isEmpty()) {
                    return List.of();
                }
                String sid = fields.get("state_student_id");
                if (sid != null && !sid.isBlank() && !sid.matches("^XX[0-9]{7}$")) {
                    return List.of(new FieldViolation(
                            "state_student_id", "invalid_format", "State student ID must match XX followed by 7 digits."));
                }
                return List.of();
            };
        }

        @Override
        public Optional<StateReportingPack> reportingPack() {
            return Optional.of(new StateReportingPack() {
                private static final String COLL = "xx_core_export";

                @Override
                public List<CollectionSpec> supportedCollections() {
                    return List.of(new CollectionSpec(COLL, "Dummy State Core Export", "text/plain; charset=utf-8", ".txt"));
                }

                @Override
                public List<CountDayEligibilityResult> evaluateCountDay(
                        DistrictSubmittingHeader header, List<StudentSubmissionRecord> students) {
                    return List.of();
                }

                @Override
                public CollectionExportResult generateCollection(
                        String collectionCode,
                        DistrictSubmittingHeader header,
                        List<StudentSubmissionRecord> students,
                        List<CourseLinkRecord> courseLinks) {
                    if (!COLL.equals(collectionCode)) {
                        throw new IllegalArgumentException("Unsupported collection: " + collectionCode);
                    }
                    if (header == null) {
                        return new CollectionExportResult(
                                collectionCode,
                                "xx-core.txt",
                                "text/plain; charset=utf-8",
                                new byte[0],
                                0,
                                List.of(new ValidationDiagnostic("ERROR", "MISSING_HEADER", 0L, null, "header", "Header is required.")));
                    }
                    return new CollectionExportResult(
                            collectionCode, "xx-core.txt", "text/plain; charset=utf-8", new byte[0], 0, List.of());
                }
            });
        }
    }

    // ---- Non-compliant negative-control fixtures (test-only) -------------------------------------------

    static final class DoubleMathOffender {
        static double compute(int credits) {
            return credits * 0.5d;
        }
    }

    static final class BigDecimalDoubleOffender {
        static BigDecimal tenth() {
            return BigDecimal.valueOf(0.1);
        }
    }

    static final class FloatArrayOffender {
        float cachedWeight;

        static int sample() {
            float[] arr = new float[1];
            arr[0] = 1.0f;
            return arr[0] > 0.5f ? 1 : 0;
        }
    }

    static final class SqlOffender {
        java.sql.Connection connection;
    }

    static final class NetOffender {
        URI endpoint;
    }

    static final class FileOffender {
        Path path;
    }

    static final class ProcessOffender {
        ProcessBuilder launcher;
    }

    // ---- Real signed plugin JAR builder helpers --------------------------------------------------------

    private static Path buildCompliantPluginJar(Path dir, String jarName) throws Exception {
        Path srcDir = Files.createDirectories(dir.resolve("plugin-src"));
        Path classesDir = Files.createDirectories(dir.resolve("plugin-classes"));
        Path source = writeSource(srcDir, "conformanceplugin/DummyXx2026Pack.java", """
                package conformanceplugin;

                import java.math.BigDecimal;
                import java.util.List;
                import java.util.Map;
                import java.util.Optional;
                import org.hydrogen.spi.CountDayAuditor;
                import org.hydrogen.spi.GraduationAuditor;
                import org.hydrogen.spi.StateCompliancePack;
                import org.hydrogen.spi.StudentFieldValidator;
                import org.hydrogen.spi.StudentFieldValidator.FieldViolation;
                import org.hydrogen.spi.attendance.CountDayReport;
                import org.hydrogen.spi.grading.GraduationAudit;
                import org.hydrogen.spi.grading.TranscriptEntry;
                import org.hydrogen.spi.reporting.StateReportingPack;

                public final class DummyXx2026Pack implements StateCompliancePack {
                    public String stateCode() { return "XX"; }
                    public int schoolYearStart() { return 2026; }
                    public String stateStudentIdLabel() { return "XX-SID"; }

                    public CountDayAuditor countDayAuditor() {
                        return input -> {
                            if (input == null) {
                                throw new NullPointerException("input");
                            }
                            return new CountDayReport(
                                    input.countDay(),
                                    new CountDayReport.Summary(0, 0, 0, 0, 0, 0, 0,
                                            new BigDecimal("0.0000"), new BigDecimal("0.0000")),
                                    List.of());
                        };
                    }

                    public GraduationAuditor graduationAuditor() {
                        return input -> {
                            for (TranscriptEntry entry : input.entries()) {
                                if (entry.creditsEarned() != null && entry.creditsEarned().signum() < 0) {
                                    throw new IllegalArgumentException("Negative credit on entry " + entry.id());
                                }
                            }
                            return new GraduationAudit("on_track", new BigDecimal("0.00"), new BigDecimal("20.00"),
                                    List.of(), List.of(), List.of());
                        };
                    }

                    public StudentFieldValidator studentFieldValidator() {
                        return fields -> {
                            if (fields == null || fields.isEmpty()) {
                                return List.of();
                            }
                            String sid = fields.get("state_student_id");
                            if (sid != null && !sid.isBlank() && !sid.matches("^XX[0-9]{7}$")) {
                                return List.of(new FieldViolation("state_student_id", "invalid_format",
                                        "State student ID must be XX followed by 7 digits."));
                            }
                            return List.of();
                        };
                    }

                    public Optional<StateReportingPack> reportingPack() {
                        return Optional.of(new DummyReportingPack());
                    }

                    private static final class DummyReportingPack implements StateReportingPack {
                        public List<CollectionSpec> supportedCollections() {
                            return List.of(new CollectionSpec("xx_core_export", "Dummy XX Export",
                                    "text/plain; charset=utf-8", ".txt"));
                        }

                        public List<CountDayEligibilityResult> evaluateCountDay(
                                DistrictSubmittingHeader header, List<StudentSubmissionRecord> students) {
                            return List.of();
                        }

                        public CollectionExportResult generateCollection(
                                String collectionCode,
                                DistrictSubmittingHeader header,
                                List<StudentSubmissionRecord> students,
                                List<CourseLinkRecord> courseLinks) {
                            if (!"xx_core_export".equals(collectionCode)) {
                                throw new IllegalArgumentException("Unsupported collection: " + collectionCode);
                            }
                            if (header == null) {
                                return new CollectionExportResult(collectionCode, "xx.txt", "text/plain; charset=utf-8",
                                        new byte[0], 0,
                                        List.of(new ValidationDiagnostic("ERROR", "MISSING_HEADER", 0L, null,
                                                "header", "Header required.")));
                            }
                            return new CollectionExportResult(collectionCode, "xx.txt", "text/plain; charset=utf-8",
                                    new byte[0], 0, List.of());
                        }
                    }
                }
                """);

        String spiLocation = Path.of(StateCompliancePack.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
        compile(classesDir, spiLocation, List.of(source));

        Manifest manifest = new Manifest();
        Attributes main = manifest.getMainAttributes();
        main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        main.put(Attributes.Name.IMPLEMENTATION_TITLE, "hydrogen-state-xx");
        main.put(Attributes.Name.IMPLEMENTATION_VERSION, "2026.1.0");
        main.putValue("Git-Commit", "conformance001");
        main.putValue("Build-Timestamp", "2026-12-23T00:00:00Z");

        Path jar = dir.resolve(jarName);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            try (var walk = Files.walk(classesDir)) {
                List<Path> classFiles = walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".class"))
                        .sorted()
                        .toList();
                for (Path cf : classFiles) {
                    String entryName = classesDir.relativize(cf).toString().replace('\\', '/');
                    out.putNextEntry(new JarEntry(entryName));
                    out.write(Files.readAllBytes(cf));
                    out.closeEntry();
                }
            }
            out.putNextEntry(new JarEntry("META-INF/services/org.hydrogen.spi.StateCompliancePack"));
            out.write("conformanceplugin.DummyXx2026Pack\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }

    private static Path writeSource(Path root, String relativePath, String content) throws IOException {
        Path target = root.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
        return target;
    }

    private static void compile(Path outputDir, String classpath, List<Path> sources) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("JDK JavaCompiler must be available").isNotNull();
        List<String> args = new java.util.ArrayList<>();
        args.add("--release");
        args.add("25");
        if (classpath != null && !classpath.isBlank()) {
            args.add("-classpath");
            args.add(classpath);
        }
        args.add("-d");
        args.add(outputDir.toString());
        for (Path src : sources) {
            args.add(src.toString());
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = compiler.run(null, null, err, args.toArray(String[]::new));
        assertThat(rc)
                .as("javac compilation failed:\n" + err.toString(StandardCharsets.UTF_8))
                .isZero();
    }

    private static Path generateKeystore(Path dir, String alias, String cn) throws Exception {
        Path ks = dir.resolve(alias + ".p12");
        run(List.of(
                jdkTool("keytool"), "-genkeypair", "-alias", alias,
                "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=" + cn + ", O=Hydrogen Conformance",
                "-validity", "365",
                "-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", STORE_PASSWORD));
        return ks;
    }

    private static X509Certificate loadCertificate(Path keystore, String alias) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            store.load(in, STORE_PASSWORD.toCharArray());
        }
        return (X509Certificate) store.getCertificate(alias);
    }

    private static Path signJar(Path jar, Path keystore, String alias, String signedName) throws Exception {
        Path signed = jar.resolveSibling(signedName);
        run(List.of(
                jdkTool("jarsigner"), "-keystore", keystore.toString(), "-storepass", STORE_PASSWORD,
                "-signedjar", signed.toString(), jar.toString(), alias));
        return signed;
    }

    private static String jdkTool(String name) {
        String exe = System.getProperty("os.name").toLowerCase().contains("win") ? name + ".exe" : name;
        return Path.of(System.getProperty("java.home"), "bin", exe).toString();
    }

    private static void run(List<String> command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        p.getInputStream().transferTo(log);
        if (p.waitFor() != 0) {
            throw new IllegalStateException("Command failed: " + command + "\n" + log.toString(StandardCharsets.UTF_8));
        }
    }
}
